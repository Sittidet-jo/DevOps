import org.devops.ConfigParser
import org.devops.CredentialConstants
import org.devops.UiHelper

def call(Map cfg = [:]) {
    def config
    if (cfg && !cfg.isEmpty()) {
        echo 'Using inline config from Jenkinsfile'
        config = cfg
    } else {
        echo 'Loading YAML config from Shared Library'
        def jobNameParts = env.JOB_NAME.split('%2F')
        def projectNameFromJob = jobNameParts[-1]
        def groupPath = jobNameParts.length > 1 ? jobNameParts[0..-2].join('/') : ''
        def configFilePath = groupPath ? "configs/${groupPath}/${projectNameFromJob}.yaml" : "configs/${projectNameFromJob}.yaml"
        config = readYaml text: libraryResource(configFilePath)
    }
    def dockerInfo = null
    def newVersion = null
    def scanGates  = [gitleaks: 'PASS', trivyFs: 'PASS']
    if (config.env) {
        echo 'Applying environment overrides from Jenkinsfile config.env...'
        config.env.each {
            key, value -> env[key] = value
            echo " - ${key} = ${value}"
        }
    }
    pipeline {
        agent any
        options {
            parallelsAlwaysFailFast()
            buildDiscarder(logRotator(numToKeepStr: '10'))
            timestamps()
        }
        triggers {
            gitlab(
                triggerOnPush: true,
                triggerOnMergeRequest: false,
                ciSkip: true,
                branchFilterType: 'NameBasedFilter',
                branchFilterName: "${config.gitlab?.sourceBranch ?: 'main'}"
            )
        }
        environment {
            PROJECT_NAME = "${config.projectName}"
            LANGUAGE = "${config.language}"
            PROJECT_TYPE = "${config.projectType}"
            GITLAB_PAT_CREDENTIALS_ID = "${config.credentials?.gitlab_text ?: CredentialConstants.GITLAB_PAT}"
            GITLAB_DEPLOY_TOKEN_ID = "${config.credentials?.gitlab    ?: CredentialConstants.GITLAB_DEPLOY}"
        }
        parameters {
            choice(
                name: 'pipelineMode',
                choices: ['Default', 'full', 'scan-only', 'scan-build', 'build-only', 'build-deploy', 'deploy-only'],
                description: UiHelper.pipelineModeDesc
            )
            string(
                name: 'customVersion',
                defaultValue: '',
                description: 'Custom version and Image tag for deploy-only mode (e.g. 1.2.3) — leave blank to auto-increment'
            )
            choice(
                name: 'deployENV',
                choices: ['Default', 'test', 'dev', 'poc', 'uat', 'prd'],
                description: UiHelper.deployEnvDesc
            )
            choice(
                name: 'forceRebuild',
                choices: ['Default', 'Yes', 'No'],
                description: UiHelper.forceRebuildDesc
            )
            choice(
                name: 'deployRegistry',
                choices: ['Default', 'gitlab', 'docker-registry'],
                description: UiHelper.deployRegistryDesc
            )
            choice(
                name: 'autoSync',
                choices: ['Default', 'Yes', 'No'],
                description: 'Yes=sync ArgoCD อัตโนมัติ | No=manual sync | Default=ใช้ค่าจาก config'
            )
            choice(
                name: 'deployStrategy',
                choices: ['Default', 'default', 'canary', 'blue/green'],
                description: UiHelper.deployStrategyDesc
            )
            choice(
                name: 'kubeHealthCheck',
                choices: ['Default', 'Yes', 'No'],
                description: 'Yes=ตรวจ pod health หลัง deploy | Default=ใช้ค่าจาก config'
            )
            choice(
                name: 'analysis',
                choices: ['Default', 'Yes', 'No'],
                description: 'Yes=เปิด Argo Rollouts analysis | Default=ใช้ค่าจาก config'
            )
            choice(
                name: 'scalingStrategy',
                choices: ['Default', 'hpa', 'vpa', 'keda'],
                description: UiHelper.scalingStrategyDesc
            )
            choice(
                name: 'dastScan',
                choices: ['Default', 'Yes', 'No'],
                description: 'Yes=รัน OWASP ZAP DAST scan | Default=ใช้ค่าจาก config (canary=Yes)'
            )
            choice(
                name: 'deployCronJobs',
                choices: ['Default', 'Yes', 'No'],
                description: 'Yes=deploy CronJobs พร้อมกัน | Default=ใช้ค่าจาก config'
            )
            choice(
                name: 'enableLogPvc',
                choices: ['Default', 'Yes', 'No'],
                description: 'Yes=mount PVC สำหรับ application logs | Default=ใช้ค่าจาก config'
            )
        }
        stages {
            stage('Setup & Checkout') {
                steps {
                    script {
                        cleanWs()
                        config = ConfigParser.toSerializable(config)
                        echo "Loaded configuration for '${config.projectName}'"
                        def isManual = false
                        try {
                            isManual = (currentBuild.rawBuild?.getCause(hudson.model.Cause$UserIdCause) != null)
                        } catch (ignore) {
                            isManual = false
                        }
                        config.isManualRun = isManual
                        config = ConfigParser.resolveRuntimeConfig(config, params)
                        config.rolloutSpec = ConfigParser.rolloutSpecFromConfig(config)
                        def d = (config.deployment ?: [:])
                        [
                            'cpuRequest', 'cpuLimit', 'memRequest', 'memLimit',
                            'readinessProbe', 'livenessProbe',
                            'containerPort', 'targetPort', 'nodePort', 'imagePullSecret',
                            'replicas', 'namespace', 'portName'
                        ].each {
                            k -> if (d.containsKey(k) && d[k] != null) {
                                config[k] = d[k]
                            }
                        }
                        config.rolloutEnabled = (config.rolloutSpec && !config.rolloutSpec.isEmpty())
                        echo "Run triggered by: ${config.isManualRun ? 'Manual User' : 'Git Commit'}"
                        echo "Effective target env: ${config.deployEnv} (autoSync=${config.autoSync}), runQualityChecks=${config.runQC}, forceRebuild=${config.forceRebuild}"
                        def srcUrl = "${config.gitlab.baseUrl}/${config.gitlab.sourcePath}.git"
                        def srcBranch = config.gitlab?.sourceBranch ?: 'main'
                        def srcCred = config.credentials?.gitlab ?: CredentialConstants.GITLAB_DEPLOY
                        utils.gitCheckout([url: srcUrl, credentialsId: srcCred, branch: srcBranch])
                        ciSetup(config)
                        def dirtyTracked = sh(
                            script: '''#!/bin/bash\nset -e\ngit diff --name-only''',
                            returnStdout: true
                        ).trim()
                        if (dirtyTracked) {
                            error "[CI Setup] Tracked repository files were modified by CI: ${dirtyTracked}"
                        }
                    }
                }
            }
            stage('Guard - Release-worthy Changes') {
                steps {
                    script {
                        if (config.isManualRun) {
                            echo 'Manual run → skip guard.'; return
                        }
                        if (!versioning.hasReleaseWorthyChanges()) {
                            currentBuild.result = 'NOT_BUILT'
                            throw new hudson.AbortException('Skip: no release-worthy changes')
                        }
                    }
                }
            }
            stage('Prepare Workspace For Test') {
                when { expression { config.doScan } }
                steps {
                    script {
                        prepareWorkspace(config)
                    }
                }
            }
            stage('Unit Test') {
                when {
                    expression { config.doScan }
                }
                steps {
                    script {
                        prepareWorkspace.runTests(config)
                    }
                }
            }
            stage('Security & Quality Scan') {
                when {
                    expression { config.doScan }
                }
                steps {
                    script {
                        scanGates = runSecurityScans(config)
                    }
                }
            }
            stage('Quality Gate') {
                when { expression { config.doScan } }
                steps {
                    script {
                        def sonarGate = sonarqube.checkQualityGate([
                            projectName               : config.projectName,
                            projectKey                : "${config.projectName}-${config.deployEnv}",
                            deployEnv                 : config.deployEnv,
                            gitlab                    : config.gitlab,
                            sonarTokenId              : config.sonarTokenId ?: CredentialConstants.SONAR_TOKEN_ENV,
                            sonarUserTokenCredentialId: config.sonarUserTokenCredentialId ?: 'SONAR_USER_TOKEN',
                            timeoutMinutes            : 20,
                            promptOnFail              : false,
                        ])
                        archiveArtifacts artifacts: [
                            // Gitleaks
                            "reports/gitleaks/gitleaks-${config.projectName}-${config.deployEnv}-*.pdf",
                            "reports/gitleaks/gitleaks-${config.projectName}-${config.deployEnv}-*.docx",
                            "reports/gitleaks/gitleaks-${config.projectName}-${config.deployEnv}-*.xlsx",
                            'reports/gitleaks/gitleaks-report.json',

                            // Trivy FS
                            "reports/trivy/fs/trivy-${config.projectName}-${config.deployEnv}-*.pdf",
                            "reports/trivy/fs/trivy-${config.projectName}-${config.deployEnv}-*.docx",
                            "reports/trivy/fs/trivy-${config.projectName}-${config.deployEnv}-*.xlsx",
                            'reports/trivy/fs/trivy-fs-report.json',
                            'reports/trivy/fs/trivy-fs-report.txt',

                            // SonarQube
                            "reports/sonarqube/sonar-${config.projectName}-${config.deployEnv}-*.pdf",
                            "reports/sonarqube/sonar-${config.projectName}-${config.deployEnv}-*.docx",
                            "reports/sonarqube/sonar-${config.projectName}-${config.deployEnv}-*.xlsx",
                        ].join(', '), allowEmptyArchive: true

                        def sonarFailed = (sonarGate != 'OK')

                        def gitleaksFailed = (scanGates?.gitleaks == 'FAIL')
                        def trivyFsFailed  = (scanGates?.trivyFs  == 'FAIL')
                        def anyFailed      = sonarFailed || gitleaksFailed || trivyFsFailed

                        echo '━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━'
                        echo 'Security & Quality Gate Summary'
                        echo "  Gitleaks  : ${gitleaksFailed ? '❌ FAIL' : '✅ PASS'}"
                        echo "  Trivy FS  : ${trivyFsFailed  ? '❌ FAIL (Intermediate — Image scan is FINAL)' : '✅ PASS'}"
                        echo "  SonarQube : ${sonarFailed     ? "❌ FAIL (${sonarGate})" : '✅ PASS'}"
                        echo '━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━'

                        if (anyFailed) {
                            def failedTools = []
                            if (gitleaksFailed) failedTools << 'Gitleaks (secrets found)'
                            if (trivyFsFailed)  failedTools << 'Trivy FS (vulns exceed threshold — Image scan is FINAL report)'
                            if (sonarFailed)    failedTools << "SonarQube (gate: ${sonarGate})"

                            if (config.pipelineMode == 'scan-only') {
                                echo "⚠️ [scan-only] Gate failed — auto-marking UNSTABLE (no deploy risk)"
                                failedTools.each { echo "  ❌ ${it}" }
                                currentBuild.result = 'UNSTABLE'
                            } else {
                                def proceed = null
                                timeout(time: 1, unit: 'HOURS') {
                                    proceed = input(
                                        message: UiHelper.gateMessage(
                                            '⚠️ Security & Quality Gate Failed!',
                                            failedTools,
                                            'Trivy Image scan ยังรอ — FINAL report อยู่ที่ขั้นตอนถัดไป'
                                        ),
                                        ok: 'Proceed (Mark Unstable)',
                                        submitterParameter: 'approver'
                                    )
                                }
                                echo "⚠️ Gate bypassed by: ${proceed}"
                                currentBuild.result = 'UNSTABLE'
                            }
                        } else {
                            echo '✅ All gates PASSED'
                        }
                    }
                }
            }
            stage('Create Release') {
                when { expression { config.doBuild || config.doDeploy } }
                steps {
                    script {
                        newVersion = versioning.createRelease([
                            language               : env.LANGUAGE,
                            gitlabTokenCredentialId: env.GITLAB_PAT_CREDENTIALS_ID,
                            repoHttps              : "${config.gitlab.baseUrl}/${config.gitlab.sourcePath}.git",
                            branch                 : (config.gitlab?.sourceBranch ?: 'main'),
                            customVersion          : "${params.customVersion}".trim()
                        ])

                        if (!newVersion) {
                            currentBuild.result = 'NOT_BUILT'
                            throw new hudson.AbortException('Skip: no release-worthy changes')
                        }
                        echo "Release created: v${newVersion}"
                    }
                }
            }
            stage('Setup Buildx') {
                when { expression { config.doBuild } }
                steps {
                    script {
                        sh """
                            docker buildx inspect mybuilder > /dev/null 2>&1 || \
                            docker buildx create --name mybuilder --driver docker-container
                            docker buildx use mybuilder
                        """
                    }
                }
            }
            stage('Build Docker Image') {
                when { expression { config.doBuild } }
                steps {
                    script {
                        echo '🐳 Building Docker Image...'
                        def envCred = (config.projectType == 'frontend')
                        ? (config.credentials?.frontend_env ?: CredentialConstants.FRONTEND_ENV)
                        : null
                        dockerInfo = myDocker.call([
                            projectName: config.projectName,
                            deployEnv: config.deployEnv,
                            customVersion: newVersion,
                            forceRebuild: config.forceRebuild,
                            sourcesPath: (config.build?.dockerfilePath ?: '.'),
                            nodeOptions: config.build?.nodeOptions,
                            buildMemory: config.build?.buildMemory,
                            nextMaxWorkers: config.build?.nextMaxWorkers,
                            gitlabImagePath: config.gitlab?.sourcePath,
                            gitlabRegistryHost: config.gitlab?.registryHost,
                            gitlabDeployTokenId: env.GITLAB_DEPLOY_TOKEN_ID,
                            envFileCredentialId: envCred,
                            builderName        : env.BUILDX_BUILDER,
                        ])
                    }
                }
            }
            stage('Resolve Image for Deploy-Only') {
                when { expression { config.pipelineMode == 'deploy-only' } }
                steps {
                    script {
                        def tag = params.customVersion?.trim() ?: params.deployImageTag?.trim()
                        if (!tag) error('deploy-only mode ต้องระบุ customVersion เพื่อใช้หา deployImageTag')

                        dockerInfo = [
                            imageTag          : tag,
                            localImage        : "${config.projectName}:${tag}",
                            gitlabRegistryImage: "${config.gitlab.registryHost}/${config.gitlab.sourcePath}:${tag}",
                        ]
                        newVersion = tag
                        echo "deploy-only: using existing image tag ${tag}"
                    }
                }
            }
            stage('Trivy Image Scan & SBOM') {
                when { expression { config.doBuild && config.doScan } }
                steps {
                    script {
                        echo '🐳 Running Trivy Image Scan (FINAL security report)...'
                        def imageGate = trivy([
                            projectName      : config.projectName,
                            deployEnv        : config.deployEnv,
                            imageName        : dockerInfo.localImage,
                            gitlab           : config.gitlab,
                            credentialsId    : env.GITLAB_DEPLOY_TOKEN_ID,
                            criticalThreshold: config.trivyCriticalThreshold,
                            highThreshold    : config.trivyHighThreshold,
                            ignoreUnfixed    : config.trivyIgnoreUnfixed != null ? config.trivyIgnoreUnfixed : true,
                        ])

                        def alreadyUnstable = (currentBuild.result == 'UNSTABLE')

                        echo '━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━'
                        echo 'Trivy Image Gate (FINAL)'
                        echo "  Trivy Image : ${imageGate == 'FAIL' ? '❌ FAIL' : '✅ PASS'}"
                        echo "  Pipeline was already UNSTABLE: ${alreadyUnstable}"
                        echo '━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━'

                        if (imageGate == 'FAIL') {
                            if (alreadyUnstable) {
                                echo '[Trivy Image] ⚠️ Image scan FAILED — already UNSTABLE, skipping prompt.'
                            } else {
                                def proceed = input(
                                    message: UiHelper.gateMessage(
                                        '⚠️ Trivy Image Scan FAILED (FINAL security report)!',
                                        ['Trivy Image (vulnerabilities exceed threshold)'],
                                        'นี่คือ FINAL security report ก่อน deploy'
                                    ),
                                    ok: 'Proceed (Mark Unstable)',
                                    submitterParameter: 'approver'
                                )
                                echo "⚠️ Image Gate bypassed by: ${proceed}"
                                currentBuild.result = 'UNSTABLE'
                            }
                        } else {
                            echo '[Trivy Image] ✅ Image scan passed'
                            if (scanGates?.trivyFs == 'FAIL') {
                                echo '[Trivy Image] NOTE: FS scan failed earlier — pipeline remains UNSTABLE'
                            }
                        }

                        sbom.call([
                            image      : dockerInfo.localImage,
                            spdxOutput : 'reports/sbom.spdx.json',
                            cdxOutput  : 'reports/sbom.cyclonedx.json'
                        ])
                    }
                }
            }
            stage('Push Images') {
                when { expression { config.doBuild } }
                steps {
                    script {
                            myDocker.pushToGitlabRegistry([
                            internalRegistryImage: dockerInfo.internalRegistryImage,
                            gitlabRegistryImage  : dockerInfo.gitlabRegistryImage,
                            gitlabRegistryHost   : config.gitlab?.registryHost,
                            gitlabDeployTokenId  : env.GITLAB_DEPLOY_TOKEN_ID
                        ])
                    }
                }
            }
            stage('Update Manifests') {
                when { expression { config.doDeploy } }
                steps {
                    script {
                        updateManifests(config: config, dockerInfo: dockerInfo)
                    }
                }
            }
            stage('Create ArgoCD App & Sync') {
                when { expression { config.doDeploy } }
                steps {
                    script {
                        argocd.call([
                            projectName        : config.projectName,
                            deployEnv          : config.deployEnv,
                            argocdCredentialsId: CredentialConstants.ARGOCD,
                            gitlabCredentialsId: config.credentials?.gitlab ?: CredentialConstants.GITLAB_DEPLOY,
                            manifestRepoUrl    : "${config.gitlab?.baseUrl}/${config.gitlab?.sourcePath}.git",
                            manifestBranch     : "${config.projectName}-manifest",
                            namespace          : (config.deployment?.namespace ?: 'default'),
                            autoSync           : config.autoSync,
                            deployStrategy     : config.deployStrategy,
                            rollout            : config.rollout
                        ])
                    }
                }
            }
            stage('DAST Scan & Canary Promotion') {
                when { expression { config.deployStrategy == 'canary' } }
                steps {
                    script {
                        def appName    = "${config.projectName}-${config.deployEnv}"
                        def argoCredId = config.credentials?.argocd ?: CredentialConstants.ARGOCD

                        if (config.dastScan == 'Yes') {
                            echo '🛡️ Starting DAST Scan for Canary Deployment...'
                            try {
                                dastScan(config)
                                if (currentBuild.result != 'FAILURE') {
                                    echo '✅ [Pipeline] DAST Passed. Promoting Rollout past 0%...'
                                    argocd.actionRollout(appName: appName, action: 'resume', credentialsId: argoCredId)
                                }
                            } catch (Exception e) {
                                echo "❌ [Pipeline] DAST Failed: ${e.message}"
                                currentBuild.result = 'FAILURE'
                                echo '[Pipeline] Aborting Rollout due to Security Failure...'
                                argocd.actionRollout(appName: appName, action: 'abort', credentialsId: argoCredId)
                                error('DAST Scan Failed: Pipeline Aborted')
                            }
                        } else {
                            echo "⏭️ DAST Scan is 'No'. Auto-promoting Canary past the 0% pause..."
                            try {
                                argocd.actionRollout(appName: appName, action: 'resume', credentialsId: argoCredId)
                                echo '✅ Successfully sent Resume command to ArgoCD.'
                            } catch (Exception e) {
                                echo "❌ [ERROR] Auto-resume failed: ${e.message}"
                            }
                        }
                    }
                }
            }
            stage('Health Check & Notify') {
                steps {
                    script {
                        def currentImageTag = dockerInfo?.imageTag ?: newVersion ?: 'unknown'
                        argocdHealthCheck(config, currentImageTag)
                    }
                }
            }
        }
        post {
            always {
                script {
                    ciPostProcess.call(
                        config: config,
                        dockerInfo: dockerInfo,
                        newVersion: newVersion
                    )
                }
            }
        }
    }
}
