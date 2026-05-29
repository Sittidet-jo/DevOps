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
        def jobNameParts       = env.JOB_NAME.split('%2F')
        def projectNameFromJob = jobNameParts[-1]
        def groupPath          = jobNameParts.length > 1 ? jobNameParts[0..-2].join('/') : ''
        def configFilePath     = groupPath ? "configs/${groupPath}/${projectNameFromJob}.yaml" : "configs/${projectNameFromJob}.yaml"
        config = readYaml text: libraryResource(configFilePath)
    }

    // ── Build Dynamic Pod YAML ───────────────────────────────────────────────
    def buildImage = 'alpine:latest' // fallback
    if (config.projectType == 'frontend') {
        buildImage = config.node?.version ?: 'node:20-alpine'
    } else if (config.language == 'go') {
        buildImage = config.go?.version ?: 'golang:1.22-alpine'
    } else {
        buildImage = config.python?.version ?: 'python:3.11-alpine'
    }

    // Normalize buildMemory (e.g. "8g" -> "8Gi", "512m" -> "512Mi") for kaniko container
    def kanikoMemLimit = (config.build?.buildMemory ?: '4Gi').toString().trim()
    if (kanikoMemLimit ==~ /(?i)\d+g$/) {
        kanikoMemLimit = kanikoMemLimit.replaceAll(/(?i)g$/, 'Gi')
    } else if (kanikoMemLimit ==~ /(?i)\d+m$/) {
        kanikoMemLimit = kanikoMemLimit.replaceAll(/(?i)m$/, 'Mi')
    }

    def podYaml = """
apiVersion: v1
kind: Pod
spec:
  imagePullSecrets:
    - name: gitlab-registry
  containers:
    - name: jnlp
      image: skywalker.inet.co.th:5050/devops/infra-gitops/jenkins-agent:latest
      resources:
        requests: { cpu: "500m", memory: "1Gi" }
        limits:   { cpu: "2", memory: "4Gi" }
      volumeMounts:
        - name: workspace
          mountPath: /home/jenkins/agent
    - name: build
      image: ${buildImage}
      command: ['/bin/sh', '-c', 'cat']
      tty: true
      resources:
        requests: { cpu: "500m", memory: "1Gi" }
        limits:   { cpu: "2", memory: "4Gi" }
      volumeMounts:
        - name: workspace
          mountPath: /home/jenkins/agent
    - name: kaniko
      image: gcr.io/kaniko-project/executor:debug
      command: ['/busybox/cat']
      tty: true
      resources:
        requests: { cpu: "1", memory: "2Gi" }
        limits:   { cpu: "2", memory: "${kanikoMemLimit}" }
      volumeMounts:
        - name: workspace
          mountPath: /home/jenkins/agent
    - name: gitleaks
      image: zricethezav/gitleaks:latest
      command: ['/bin/sh', '-c', 'cat']
      tty: true
      resources:
        requests: { cpu: "200m", memory: "256Mi" }
        limits:   { cpu: "500m", memory: "512Mi" }
      volumeMounts:
        - name: workspace
          mountPath: /home/jenkins/agent
  volumes:
    - name: workspace
      emptyDir: {}
""".stripIndent()

    def dockerInfo  = null
    def newVersion  = null
    def scanGates   = [gitleaks: 'PASS', trivyFs: 'PASS']
    def syncSkipped = false
    def scanZipPath = null   // set when zip is created at quality gate; passed to ciPostProcess to avoid re-zipping
    if (config.env) {
        echo 'Applying environment overrides from Jenkinsfile config.env...'
        config.env.each { key, value ->
            if (value != null) {
                env[key] = value
                echo " - ${key} = ${value}"
            } else {
                echo " - ${key} = (skipped — null)"
            }
        }
    }
    pipeline {
        agent {
            kubernetes {
                yaml podYaml
            }
        }
        options {
            parallelsAlwaysFailFast()
            buildDiscarder(logRotator(numToKeepStr: '10'))
            timestamps()
            // Queue builds instead of killing them. Milestone will handle superseding logic.
            disableConcurrentBuilds()
            timeout(time: 2, unit: 'HOURS')
        }
        triggers {
            gitlab(
                triggerOnPush         : true,
                triggerOnMergeRequest : false,
                ciSkip                : true,
                branchFilterType      : 'NameBasedFilter',
                branchFilterName      : "${config.gitlab?.sourceBranch ?: 'main'}"
            )
        }
        environment {
            PROJECT_NAME              = "${config.projectName}"
            LANGUAGE                  = "${config.language}"
            PROJECT_TYPE              = "${config.projectType}"
            GITLAB_PAT_CREDENTIALS_ID = "${config.credentials?.gitlab_text ?: CredentialConstants.GITLAB_PAT}"
            GITLAB_DEPLOY_TOKEN_ID    = "${config.credentials?.gitlab    ?: CredentialConstants.GITLAB_DEPLOY}"
        }
        parameters {
            choice(
                name: 'pipelineMode',
                choices: [
                    'Default',
                    'scan-only',                  // scan อย่างเดียว
                    'scan-build',                 // scan + build (ไม่ deploy)
                    'scan-build-deploy-all',      // scan + build + deploy api + cronjob
                    'scan-build-deploy-app',      // scan + build + deploy เฉพาะ api
                    'scan-build-deploy-cronjob',  // scan + build + deploy เฉพาะ cronjob
                    'build-deploy-all',           // build + deploy api + cronjob
                    'build-deploy-app',           // build + deploy เฉพาะ api
                    'build-deploy-cronjob',       // build + deploy เฉพาะ cronjob
                    'build-only',                 // build อย่างเดียว
                    'deploy-all',                 // deploy api + cronjob
                    'deploy-app',                 // deploy เฉพาะ api
                    'deploy-cronjob',             // deploy เฉพาะ cronjob
                ],
                description: '''\
Pipeline execution mode — ความหมายของ suffix:
  -all     = deploy ทั้ง api และ cronjob
  -cronjob = deploy เฉพาะ cronjob ไม่แตะ api
  -app     = deploy เฉพาะ api ไม่แตะ cronjob
  (ไม่มี suffix deploy) = ขึ้นอยู่กับ group ด้านบน'''
            )
            string(
                name: 'customVersion',
                defaultValue: '',
                description: '''\
Custom version / image tag (e.g. 1.2.3)
- build modes   : กำหนด version ที่จะ build
- deploy modes  : ระบุ image tag ที่มีอยู่แล้วใน registry
- ถ้าว่าง        : auto-increment หรือใช้ latest git tag'''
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
                description: 'Yes=รัน OWASP ZAP DAST scan | Default=ใช้ค่าจาก config'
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
                        // Milestone 10: Ensures older builds abort if a newer build reaches checkout
                        milestone(10)
                        cleanWs()
                        config = ConfigParser.toSerializable(config)
                        echo "Loaded configuration for '${config.projectName}'"
                        def isManual = false
                        try {
                            isManual = (currentBuild.rawBuild?.getCause(hudson.model.Cause$UserIdCause) != null)
                        } catch (ignore) { isManual = false }
                        config.isManualRun = isManual
                        config = ConfigParser.resolveRuntimeConfig(config, params)
                        config.rolloutSpec = ConfigParser.rolloutSpecFromConfig(config)
                        def d = (config.deployment ?: [:])
                        ['cpuRequest', 'cpuLimit', 'memRequest', 'memLimit',
                         'readinessProbe', 'livenessProbe',
                         'containerPort', 'targetPort', 'nodePort', 'imagePullSecret',
                         'replicas', 'namespace', 'portName'
                        ].each { k ->
                            if (d.containsKey(k) && d[k] != null) config[k] = d[k]
                        }
                        config.rolloutEnabled = (config.rolloutSpec && !config.rolloutSpec.isEmpty())
                        echo "Run triggered by : ${config.isManualRun ? 'Manual User' : 'Git Commit'}"
                        echo "Pipeline mode    : ${config.pipelineMode}"
                        echo "Flags            : doScan=${config.doScan} | doBuild=${config.doBuild} | doDeploy=${config.doDeploy} | doCronOnly=${config.doCronOnly} | deployCronJobs=${config.deployCronJobs}"
                        echo "Env              : ${config.deployEnv} | autoSync=${config.autoSync} | forceRebuild=${config.forceRebuild}"
                        def srcUrl    = "${config.gitlab.baseUrl}/${config.gitlab.sourcePath}.git"
                        def srcBranch = config.gitlab?.sourceBranch ?: 'main'
                        def srcCred   = config.credentials?.gitlab ?: CredentialConstants.GITLAB_DEPLOY
                        utils.gitCheckout([url: srcUrl, credentialsId: srcCred, branch: srcBranch])
                        ciSetup(config)
                        writeFile file: '/tmp/zip_scan_reports.sh',
                                  text: libraryResource('scripts/zip_scan_reports.sh')
                    }
                }
            }
            stage('Guard - Release-worthy Changes') {
                steps {
                    script {
                        if (!config.isManualRun) {
                            if (!versioning.hasReleaseWorthyChanges()) {
                                currentBuild.result = 'NOT_BUILT'
                                throw new hudson.AbortException('Skip: no release-worthy changes')
                            }
                            echo '✅ Release-worthy changes detected — proceeding'
                        }
                    }
                }
            }
            stage('Prepare Workspace For Test') {
                when { expression { config.doScan } }
                options { timeout(time: 15, unit: 'MINUTES') }
                steps {
                    script {
                        prepareWorkspace(config)
                    }
                }
            }
            stage('Lint') {
                when { expression { config.doScan } }
                options { timeout(time: 10, unit: 'MINUTES') }
                steps { script { prepareWorkspace.runLint(config) } }
            }
            stage('Unit Test') {
                when { expression { config.doScan } }
                options { timeout(time: 20, unit: 'MINUTES') }
                steps { script { prepareWorkspace.runTests(config) } }
            }
            stage('Security & Quality Scan') {
                when { expression { config.doScan } }
                steps { script { scanGates = runSecurityScans(config) } }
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
                            "reports/gitleaks/gitleaks-${config.projectName}-${config.deployEnv}-*.pdf",
                            "reports/gitleaks/gitleaks-${config.projectName}-${config.deployEnv}-*.docx",
                            "reports/gitleaks/gitleaks-${config.projectName}-${config.deployEnv}-*.xlsx",
                            'reports/gitleaks/gitleaks-report.json',
                            "reports/trivy/fs/trivy-${config.projectName}-${config.deployEnv}-*.pdf",
                            "reports/trivy/fs/trivy-${config.projectName}-${config.deployEnv}-*.docx",
                            "reports/trivy/fs/trivy-${config.projectName}-${config.deployEnv}-*.xlsx",
                            'reports/trivy/fs/trivy-fs-report.json',
                            'reports/trivy/fs/trivy-fs-report.txt',
                            "reports/sonarqube/sonar-${config.projectName}-${config.deployEnv}-*.pdf",
                            "reports/sonarqube/sonar-${config.projectName}-${config.deployEnv}-*.docx",
                            "reports/sonarqube/sonar-${config.projectName}-${config.deployEnv}-*.xlsx",
                        ].join(', '), allowEmptyArchive: true

                        def sonarFailed    = (sonarGate != 'OK')
                        def gitleaksFailed = (scanGates?.gitleaks == 'FAIL')
                        def trivyFsFailed  = (scanGates?.trivyFs  == 'FAIL')
                        def anyFailed      = sonarFailed || gitleaksFailed || trivyFsFailed

                        echo '━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━'
                        echo 'Security & Quality Gate Summary'
                        echo "  Gitleaks  : ${gitleaksFailed ? '❌ FAIL' : '✅ PASS'}"
                        echo "  Trivy FS  : ${trivyFsFailed  ? '❌ FAIL (Intermediate — Image scan is FINAL)' : '✅ PASS'}"
                        echo "  SonarQube : ${sonarFailed    ? "❌ FAIL (${sonarGate})" : '✅ PASS'}"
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
                                // ── Zip reports, send to Discord, then block on input ──
                                try {
                                    def zipName   = "scan-reports-sast-${config.projectName}-${config.deployEnv}-${env.BUILD_NUMBER}.zip"
                                    def zipStatus = sh(script: "bash /tmp/zip_scan_reports.sh '${zipName}'", returnStatus: true)
                                    if (zipStatus == 0) scanZipPath = zipName
                                } catch (e) {
                                    echo "⚠️ Scan zip creation failed: ${e.message}"
                                }
                                notifier.sendScanGateToDiscord([
                                    webhookCredentialId: config.credentials?.discord ?: 'DISCORD_WEBHOOK_URL',
                                    projectName        : config.projectName,
                                    deployEnv          : config.deployEnv,
                                    gitleaksFailed     : gitleaksFailed,
                                    trivyFsFailed      : trivyFsFailed,
                                    sonarFailed        : sonarFailed,
                                    sonarGate          : sonarGate,
                                    scanZipPath        : scanZipPath,
                                ])
                                notifier.sendScanGatePromptToBot(config, [
                                    gitleaksFailed: gitleaksFailed,
                                    trivyFsFailed : trivyFsFailed,
                                    sonarFailed   : sonarFailed,
                                    sonarGate     : sonarGate,
                                ])

                                def proceed = null
                                timeout(time: 1, unit: 'HOURS') {
                                    proceed = input(
                                        id     : 'QualityGate',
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
                when { expression { config.doBuild } }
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
                            throw new hudson.AbortException('Skip: semantic-release found no release-worthy commits')
                        }
                        echo "✅ Version: v${newVersion}"
                    }
                }
            }
            stage('Build & Push Image') {
                when { expression { config.doBuild } }
                options { timeout(time: 30, unit: 'MINUTES') }
                steps {
                    script {
                        // Milestone 20: Pre-build checkpoint
                        milestone(20)
                        echo 'Building Docker Image with Kaniko...'
                        def envCred = null
                        if (config.projectType == 'frontend') {
                            def credConfig = config.credentials?.frontend_env
                            if (credConfig instanceof Map) {
                                envCred = credConfig[config.deployEnv]
                            } else {
                                def projectKey = config.projectName.toUpperCase().replace('-', '_')
                                envCred = "${projectKey}_${config.deployEnv.toUpperCase()}"
                            }
                        }
                        dockerInfo = imageBuilder.call([
                            projectName        : config.projectName,
                            deployEnv          : config.deployEnv,
                            customVersion      : newVersion,
                            forceRebuild       : config.forceRebuild,
                            sourcesPath        : (config.build?.dockerfilePath ?: '.'),
                            nodeOptions        : config.build?.nodeOptions,
                            buildMemory        : config.build?.buildMemory,
                            nextMaxWorkers     : config.build?.nextMaxWorkers,
                            gitlabImagePath    : config.gitlab?.sourcePath,
                            gitlabRegistryHost : config.gitlab?.registryHost,
                            gitlabDeployTokenId: env.GITLAB_DEPLOY_TOKEN_ID,
                            envFileCredentialId: envCred,
                            envCredType        : config.credentials?.frontend_env_type ?: 'file',
                        ])
                    }
                }
            }
            stage('Resolve Image for Deploy') {
                when { expression { !config.doBuild && (config.doDeploy || config.doCronOnly) } }
                steps {
                    script {
                        def tag = params.customVersion?.trim()
                        if (!tag) {
                            tag = sh(
                                script: "git describe --tags --abbrev=0 2>/dev/null || echo 'latest'",
                                returnStdout: true
                            ).trim()
                            echo "No customVersion specified — resolved from git tag: ${tag}"
                        }
                        def registryImage = "${config.gitlab.registryHost}/${config.gitlab.sourcePath}/${config.deployEnv}:${tag}"
                        dockerInfo = [
                            imageTag           : tag,
                            localImage         : "${config.projectName}:${tag}",
                            gitlabRegistryImage: registryImage,
                        ]
                        newVersion = tag
                        echo "[${config.pipelineMode}] Resolved image: ${registryImage}"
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
                            imageName        : dockerInfo.gitlabRegistryImage,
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
                                if (!scanZipPath) {
                                    try {
                                        def zipName   = "scan-reports-image-${config.projectName}-${config.deployEnv}-${env.BUILD_NUMBER}.zip"
                                        def zipStatus = sh(script: "bash /tmp/zip_scan_reports.sh '${zipName}'", returnStatus: true)
                                        if (zipStatus == 0) scanZipPath = zipName
                                    } catch (e) {
                                        echo "⚠️ Trivy Image zip creation failed: ${e.message}"
                                    }
                                    notifier.sendScanGateToDiscord([
                                        webhookCredentialId: config.credentials?.discord ?: 'DISCORD_WEBHOOK_URL',
                                        projectName        : config.projectName,
                                        deployEnv          : config.deployEnv,
                                        scanZipPath        : scanZipPath,
                                    ])
                                }
                                notifier.sendScanGatePromptToBot(config, [
                                    trivyImageFailed: true,
                                    inputId         : 'TrivyImageGate',
                                ])
                                def proceed = input(
                                    id     : 'TrivyImageGate',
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
                            image        : dockerInfo.gitlabRegistryImage,
                            credentialsId: env.GITLAB_DEPLOY_TOKEN_ID,
                            spdxOutput   : 'reports/sbom.spdx.json',
                            cdxOutput    : 'reports/sbom.cyclonedx.json'
                        ])
                    }
                }
            }
            stage('Update Manifests') {
                when { expression { config.doDeploy || config.doCronOnly } }
                steps {
                    script {
                        // Milestone 30: Pre-deploy checkpoint
                        milestone(30)
                        updateManifests(config: config, dockerInfo: dockerInfo)
                    }
                }
            }
            stage('Create ArgoCD App & Sync') {
                when { expression { config.doDeploy || config.doCronOnly } }
                steps {
                    script {
                        def argoArgs = [
                            projectName        : config.projectName,
                            deployEnv          : config.deployEnv,
                            argocdCredentialsId: CredentialConstants.ARGOCD,
                            gitlabCredentialsId: config.credentials?.gitlab ?: CredentialConstants.GITLAB_DEPLOY,
                            manifestRepoUrl    : "${config.gitlab?.baseUrl}/${config.gitlab?.sourcePath}.git",
                            manifestBranch     : "${config.projectName}-manifest",
                            namespace          : (config.deployment?.namespace ?: 'default'),
                            autoSync           : config.autoSync,
                            deployStrategy     : config.deployStrategy,
                            rollout            : config.rollout,
                            doDeploy           : config.doDeploy,
                            deployCronJobs     : config.deployCronJobs,
                            doCronOnly         : config.doCronOnly,
                        ]

                        if (config.autoSync != 'Yes' && (config.doDeploy || config.doCronOnly)) {
                            argocd.call(argoArgs + [skipSync: true])
                            notifier.sendSyncPromptToBot(config)

                            def proceed       = false
                            def timedOut      = false
                            def appName       = "${config.projectName}-app-${config.deployEnv}"
                            def cronAppName   = "${config.projectName}-cronjob-${config.deployEnv}"
                            def argoCredId    = config.credentials?.argocd ?: CredentialConstants.ARGOCD
                            def discordCredId = config.credentials?.discord ?: 'DISCORD_WEBHOOK_URL'

                            try {
                                timeout(time: 30, unit: 'MINUTES') {
                                    input(
                                        id     : 'Sync',
                                        message: 'Auto-sync is disabled. Run ArgoCD sync now to proceed with deployment?',
                                        ok     : 'Proceed'
                                    )
                                    proceed = true
                                }
                            } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
                                timedOut = e.causes.any { it instanceof org.jenkinsci.plugins.workflow.steps.TimeoutStepExecution.ExceededTimeout }
                                echo timedOut
                                    ? '⏰ Sync timed out after 30 minutes — deployment and DAST will be skipped.'
                                    : '⏭️ Sync skipped by user — deployment and DAST will be skipped.'
                            }

                            def argoSyncStatus = 'N/A'
                            if (proceed) {
                                if (config.doDeploy) {
                                    argoSyncStatus = argocd.syncAndGetStatus(appName: appName, credentialsId: argoCredId)
                                }
                                if (config.deployCronJobs == 'Yes' || config.doCronOnly == true) {
                                    argoSyncStatus = argocd.syncAndGetStatus(appName: cronAppName, credentialsId: argoCredId)
                                }
                            } else {
                                syncSkipped = true
                            }

                            notifier.sendSyncResultToDiscord([
                                webhookCredentialId: discordCredId,
                                projectName        : config.projectName,
                                deployEnv          : config.deployEnv,
                                imageTag           : newVersion,
                                result             : proceed ? 'proceed' : (timedOut ? 'timeout' : 'skip'),
                                argoSyncStatus     : argoSyncStatus
                            ])
                        } else {
                            argocd.call(argoArgs + [skipSync: false])
                        }
                    }
                }
            }
            stage('DAST Scan') {
                when { expression {
                    config.dastScan == 'Yes' && !config.doCronOnly && config.doDeploy && !syncSkipped
                } }
                steps {
                    script {
                        def appName    = "${config.projectName}-app-${config.deployEnv}"
                        def argoCredId = config.credentials?.argocd ?: CredentialConstants.ARGOCD
                        def isCanary   = config.deployStrategy == 'canary'
                        echo '🛡️ Starting DAST Scan...'
                        def dastFailed = false
                        try {
                            dastScan(config)
                        } catch (Exception e) {
                            echo "❌ [Pipeline] DAST Failed: ${e.message}"
                            dastFailed = true
                        }

                        if (!dastFailed) {
                            echo '✅ [Pipeline] DAST Passed.'
                            if (isCanary) {
                                echo '[Pipeline] Promoting canary rollout past 0%...'
                                argocd.actionRollout(appName: appName, action: 'resume', credentialsId: argoCredId)
                            }
                        } else {
                            def dastZipPath = null
                            try {
                                def zipName   = "scan-reports-dast-${config.projectName}-${config.deployEnv}-${env.BUILD_NUMBER}.zip"
                                def zipStatus = sh(script: "bash /tmp/zip_scan_reports.sh '${zipName}'", returnStatus: true)
                                if (zipStatus == 0) dastZipPath = zipName
                            } catch (e) {
                                echo "⚠️ DAST zip creation failed: ${e.message}"
                            }
                            notifier.sendScanGateToDiscord([
                                webhookCredentialId: config.credentials?.discord ?: 'DISCORD_WEBHOOK_URL',
                                projectName        : config.projectName,
                                deployEnv          : config.deployEnv,
                                scanZipPath        : dastZipPath,
                            ])
                            notifier.sendScanGatePromptToBot(config, [
                                dastFailed: true,
                                inputId   : 'DastGate',
                            ])
                            def gateHint = isCanary
                                ? 'Resume = promote canary (UNSTABLE) | Abort = degrade rollout (FAILED)'
                                : 'Proceed = continue deployment (UNSTABLE) | Abort = fail pipeline (FAILED)'
                            def gateOk = isCanary ? 'Resume Canary (Mark Unstable)' : 'Proceed (Mark Unstable)'
                            try {
                                timeout(time: 1, unit: 'HOURS') {
                                    def proceed = input(
                                        id     : 'DastGate',
                                        message: UiHelper.gateMessage(
                                            '⚠️ DAST Scan FAILED — awaiting decision!',
                                            ['OWASP ZAP (vulnerabilities found in deployed application)'],
                                            gateHint
                                        ),
                                        ok: gateOk,
                                        submitterParameter: 'approver'
                                    )
                                    echo "⚠️ DAST Gate bypassed by: ${proceed}"
                                    if (isCanary) {
                                        argocd.actionRollout(appName: appName, action: 'resume', credentialsId: argoCredId)
                                    }
                                    currentBuild.result = 'UNSTABLE'
                                }
                            } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
                                if (isCanary) {
                                    echo '🛑 DAST Gate aborted — degrading rollout...'
                                    argocd.actionRollout(appName: appName, action: 'abort', credentialsId: argoCredId)
                                }
                                error('DAST Scan Failed: pipeline aborted by user')
                            }
                        }
                    }
                }
            }
            stage('Auto-Promote Canary') {
                when {
                    expression {
                        config.deployStrategy == 'canary' &&
                        config.dastScan != 'Yes' &&
                        !config.doCronOnly && config.doDeploy && !syncSkipped
                    }
                }
                steps {
                    script {
                        def appName    = "${config.projectName}-app-${config.deployEnv}"
                        def argoCredId = config.credentials?.argocd ?: CredentialConstants.ARGOCD
                        argocd.actionRollout(appName: appName, action: 'resume', credentialsId: argoCredId)
                    }
                }
            }
            stage('Health Check & Notify') {
                steps {
                    script {
                        if (syncSkipped) {
                            echo '⏭️ Sync was skipped — skipping health check.'
                            return
                        }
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
                        config      : config,
                        dockerInfo  : dockerInfo,
                        newVersion  : newVersion,
                        syncSkipped : syncSkipped,
                        scanZipPath : scanZipPath
                    )
                }
            }
        }
    }
}

