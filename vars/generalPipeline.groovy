// vars/generalPipeline.groovy
import org.devops.ConfigParser

def resolveImage(String declaredImage) {
  if (declaredImage.contains("/")) return declaredImage
    
  return "skywalker.inet.co.th:5050/devops/jenkins-shared-library/ci-${declaredImage}"
}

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

  if (config.env) {
    echo 'Applying environment overrides from Jenkinsfile config.env...'
    config.env.each { key, value ->
      env."${key}" = value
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
        PROJECT_NAME               = "${config.projectName}"
        LANGUAGE                   = "${config.language}"
        PROJECT_TYPE               = "${config.projectType}"
        GITLAB_PAT_CREDENTIALS_ID = "${config.credentials?.gitlab_text ?: 'GITLAB_PAT_CREDENTIALS'}"
        GITLAB_DEPLOY_TOKEN_ID     = "${config.credentials?.gitlab ?: 'GITLAB_CREDENTIALS'}"
      }

      parameters {
        // --- Section 1: Introduction ---
        separator(sectionHeader: 'ℹ️ NOTE: Options marked as "Default" will use the values defined in the project configuration file.', 
                  sectionHeaderStyle: 'background-color: #e6f7ff; color: #00529B; border: 1px solid #b8daff; padding: 8px; text-align: center; border-radius: 4px; font-weight: normal; font-size: 14px;',
                  separatorStyle: 'border-width: 0; margin-bottom: 10px;')

        // --- Section 2: Release Info ---
        separator(sectionHeader: 'Release Information', 
                  sectionHeaderStyle: 'background-color: #f0f0f0; color: #333; font-weight: bold; padding: 5px; border-left: 5px solid #007bff;',
                  separatorStyle: 'border-width: 0')

        string(name: 'customVersion', defaultValue: '', 
               description: '🔖 <b>Custom Version:</b> Specify a version (e.g., 1.2.3) to force a release, or leave blank for <b>Auto-increment</b>.')

        // --- Section 3: Env & Strategy ---
        separator(sectionHeader: 'Environment & Strategy', 
                  sectionHeaderStyle: 'background-color: #f0f0f0; color: #333; font-weight: bold; padding: 5px; border-left: 5px solid #28a745;',
                  separatorStyle: 'margin-top: 15px;')

        choice(name: 'deployENV', choices: ['Default', 'test','dev', 'poc', 'uat', 'prd'], 
               description: '🌍 <b>Target Environment:</b> Select the destination environment (Default = Use Config File).')

        choice(name: 'deployRegistry', choices: ['Default', 'gitlab', 'docker-registry'], 
               description: '📦 <b>Container Registry:</b> Choose where to push the Docker Image.')

        choice(name: 'deployStrategy', choices: ['Default', 'deployment', 'canary', 'blue/green'], 
               description: '🚀 <b>Deployment Strategy:</b> Choose deployment method (Canary/Blue-Green requires Argo Rollouts).')

        // --- Section 4: Build & QC ---
        separator(sectionHeader: 'Build & Quality Checks', 
                  sectionHeaderStyle: 'background-color: #f0f0f0; color: #333; font-weight: bold; padding: 5px; border-left: 5px solid #ffc107;',
                  separatorStyle: 'margin-top: 15px;')

        choice(name: 'runQualityChecks', choices: ['Default', 'Yes', 'No'], 
               description: '🔍 <b>Quality Checks:</b> Run Unit Tests, Linting, and SonarQube?')

        choice(name: 'forceRebuild', choices: ['Default', 'Yes', 'No'], 
               description: '🔨 <b>Force Rebuild:</b> Ignore Docker cache and rebuild fresh? (Recommended for Base Image updates).')

        // --- Section 5: GitOps ---
        separator(sectionHeader: 'GitOps (ArgoCD) & Scaling', 
                  sectionHeaderStyle: 'background-color: #f0f0f0; color: #333; font-weight: bold; padding: 5px; border-left: 5px solid #ff4410;',
                  separatorStyle: 'margin-top: 15px;')

        choice(name: 'createApp', choices: ['Default', 'Yes', 'No'], 
               description: '🐙 <b>ArgoCD App:</b> Automatically create/update the ArgoCD Application if missing?')

        choice(name: 'autoSync', choices: ['Default', 'Yes', 'No'], 
               description: '🔄 <b>Auto Sync:</b> Trigger ArgoCD to sync immediately after manifest update?')

        choice(name: 'scalingStrategy', choices: ['Default', 'hpa', 'vpa', 'keda'], 
               description: '📈 <b>Scaling Strategy:</b> Choose autoscaling method (HPA=CPU/Ram, KEDA=Event).')

        choice(name: 'kubeHealthCheck', choices: ['Default', 'Yes', 'No'], 
               description: '🏥 <b>Health Check:</b> Wait for Pods to be Ready before finishing the job?')

        choice(name: 'analysis', choices: ['Default', 'Yes', 'No'], 
               description: '📊 <b>Argo Analysis:</b> Run Smoke Test/Analysis steps during Canary deployment?')

        // --- Section 6: Security ---
        separator(sectionHeader: 'DAST Security Scan', 
                  sectionHeaderStyle: 'background-color: #f0f0f0; color: #333; font-weight: bold; padding: 5px; border-left: 5px solid #fff30e;',
                  separatorStyle: 'margin-top: 15px;')

        choice(name: 'dastScan', choices: ['Default', 'Yes', 'No'], 
               description: '🛡️ <b>DAST Scan:</b> Perform dynamic security scanning with OWASP ZAP?')
      }

      stages {
        stage('Setup & Checkout') {
          steps {
            script {
              config = ConfigParser.toSerializable(config)
              echo "Loaded configuration for '${config.projectName}'"

              def isManual = false
              try {
                isManual = (currentBuild.rawBuild?.getCause(hudson.model.Cause$UserIdCause) != null)
              } catch (ignore) { isManual = false }
              config.isManualRun = isManual

              config = ConfigParser.resolveRuntimeConfig(config, params)
              // config = ensureApiSpecConfig(config)
              config.rolloutSpec = ConfigParser.rolloutSpecFromConfig(config)
              def d = (config.deployment ?: [:])
              ['cpuRequest', 'cpuLimit', 'memRequest', 'memLimit',
              'readinessProbe','livenessProbe',
              'containerPort','targetPort','nodePort','imagePullSecret',
              'replicas','namespace','portName'
              ].each { k ->
                if (d.containsKey(k) && d[k] != null) { config[k] = d[k] }
              }
              config.rolloutEnabled = (config.rolloutSpec && !config.rolloutSpec.isEmpty())
              echo "rolloutEnabled=${config.rolloutEnabled}, rolloutSpec=${config.rolloutSpec}"

              if (config.python?.version) {
                  config.python.version = resolveImage(config.python.version)
                  echo "🔧 Resolved Python Image: ${config.python.version}"
              }
              if (config.node?.version) {
                  config.node.version = resolveImage(config.node.version)
                  echo "🔧 Resolved Node Image: ${config.node.version}"
              }

              echo "Run triggered by: ${ (config.isManualRun) ? 'Manual User' : 'Git Commit' }"
              echo "Effective target env: ${config.deployEnv} (autoSync=${config.enableAutoSync}), runQualityChecks=${config.runQC}, forceRebuild=${config.forceRebuild}, deployRegistry=${config.deployRegistry}, autoSync=${config.autoSync}, deployStrategy=${config.deployStrategy}, kubeHealthCheck=${config.kubeHealthCheck}, analysis=${config.analysis}"

              def srcUrl   = "${config.gitlab.baseUrl}/${config.gitlab.sourcePath}.git"
              def srcBranch = config.gitlab?.sourceBranch ?: 'main'
              def srcCred  = config.credentials?.gitlab ?: 'GITLAB_CREDENTIALS'

              def credsBackup = config.credentials ? readJSON(text: writeJSON(returnText:true, json: config.credentials)) : [:]

              utils.gitCheckout([ url: srcUrl, credentialsId: srcCred, branch: srcBranch ])

              ciSetup(config)

              def dirtyTracked = sh(
                script: '''#!/bin/bash
                  set -e
                  git diff --name-only
                ''',
                returnStdout: true
              ).trim()
              if (dirtyTracked) {
                error """[CI Setup] Tracked repository files were modified by CI:
              ${dirtyTracked}
              This breaks deterministic installs (e.g. yarn --frozen-lockfile). Fix CI setup or repo files.
              """
              }

              config = readJSON text: writeJSON(returnText: true, json: config)

              if (credsBackup) {
                config.credentials = credsBackup
              }

              echo "isManualRun=${config.isManualRun}, deployEnv=${config.deployEnv}, runQC=${config.runQC}, forceRebuild=${config.forceRebuild}, deployRegistry=${config.deployRegistry}, autoSync=${config.autoSync}, kubeHealthCheck=${config.kubeHealthCheck}, analysis=${config.analysis}"
              }
            }
          }

        stage('Guard: Release-worthy changes') {
          steps {
            script {
              if (config.isManualRun) {
                echo 'Manual rerun → skip guard.'
                return
              }

              def lastTag = sh(script: 'git describe --tags --abbrev=0 2>/dev/null || true',
                                          returnStdout: true).trim()

              if (!lastTag) { echo 'No previous tag — continue.'; return }

              def logs = sh(script: "git log --format='%s%n%b' ${lastTag}..HEAD",
                                        returnStdout: true)

              writeFile file: 'commits_since_last_tag.txt', text: logs

              // (feat|fix|perf|revert)
              def hasReleaseType = (sh(
                script: "grep -E -i -q '^(feat|fix|perf|revert)(\\([^)]+\\))?(!)?:' commits_since_last_tag.txt",
                returnStatus: true
              ) == 0)

              // Breaking change: '!' all type and footer/header BREAKING CHANGE(S):
              def hasExclamationBreaking = (sh(
                script: "grep -E -i -q '^([a-z]+)(\\([^)]+\\))?!:' commits_since_last_tag.txt",
                returnStatus: true
              ) == 0)

              def hasBreakingFooter = (sh(
                script: "grep -E -i -q '^BREAKING CHANGE(S)?:' commits_since_last_tag.txt",
                returnStatus: true
              ) == 0)

              def hasVersionOverride = (sh(
                // "release: v1.2.3" or "release: 1.2.3"
                script: '''grep -E -q '(^|[[:space:]])release:[[:space:]]v?[0-9]+\\.[0-9]+\\.[0-9]+([-.][0-9A-Za-z.]+)?([[:space:]]|$)' commits_since_last_tag.txt''',
                returnStatus: true
              ) == 0)

              def hasBreakingChange = (hasExclamationBreaking || hasBreakingFooter)

              if (hasReleaseType || hasBreakingChange || hasVersionOverride) {
                echo 'Release-worthy changes detected.'
              } else {
                echo "No release-worthy change since ${lastTag}. Aborting."
                currentBuild.result = 'NOT_BUILT'
                throw new hudson.AbortException('Skip non-release push')
              }
            }
          }
        }

        stage('Create Release') {
          steps {
            script {
              newVersion = versioning.createRelease([
                  language: env.LANGUAGE,
                  gitlabTokenCredentialId: env.GITLAB_PAT_CREDENTIALS_ID,
                  repoHttps: "${config.gitlab.baseUrl}/${config.gitlab.sourcePath}.git",
                  branch: (config.gitlab?.sourceBranch ?: 'main'),\
                  customVersion: (config.isManualRun ? params.customVersion : '') 
              ])

              if (!newVersion) {
                  currentBuild.result = 'NOT_BUILT'
                  error("Stopping pipeline: No release-worthy changes detected.")
              }

              echo "Release created: v${newVersion}"
            }
          }
        }

        stage('Prepare Tekton Infrastructure') {
            steps {
                script {
                    tektonRunner.setupTemplates(config)
                }
            }
        }

        stage('Prepare Workspace (Clone & Install)') {
            steps {
                script {
                    echo "[Tekton] Preparing Workspace (Clone & Install Dependencies)..."

                    def installTask = (config.projectType == 'frontend') ? 'task-ci-frontend-install' : 'task-ci-backend-install'

                    def installParams = [
                        'git-url': "${config.gitlab.baseUrl}/${config.gitlab.sourcePath}.git",
                        'git-revision': config.gitlab?.sourceBranch ?: 'main',
                        'node-options': config.build?.nodeOptions ?: ''
                    ]

                    if (config.projectType == 'backend' && config.python?.version) {
                        installParams.put('python-image', config.python.version)
                    }

                    if (config.projectType == 'frontend' && config.node?.version) {
                        installParams.put('node-image', config.node.version)
                    }

                    tektonRunner.runTask(
                        config: config,
                        taskName: installTask,
                        params: installParams
                    )
                }
            }
        }

        stage('Security Scanning') {
            steps {
                script {
                    def tasks = [:]

                    def commonParams = [
                        'git-url': "${config.gitlab.baseUrl}/${config.gitlab.sourcePath}.git",
                        'git-revision': config.gitlab?.sourceBranch ?: 'main'
                    ]

                    if (config.runQC == 'Yes') {
                        tasks["Unit Test"] = {
                            def testTask = (config.projectType == 'frontend') ? 'task-ci-frontend-test' : 'task-ci-backend-test'
                            def testParams = commonParams.clone()

                            if (config.projectType == 'backend') {
                                if (config.python?.unitTestCmd) {
                                    testParams.put('test-cmd', config.python.unitTestCmd)
                                }
                                if (config.python?.version) {
                                    testParams.put('python-image', config.python.version)
                                }
                            } else if (config.projectType == 'frontend') {
                                if (config.node?.version) {
                                    testParams.put('node-image', config.node.version)
                                }
                            }

                            tektonRunner.runTask(
                                config: config,
                                taskName: testTask,
                                params: testParams,
                                artifacts: ['coverage.xml', 'test-report.xml']
                            )
                        }

                        tasks["Trivy Scan"] = {
                            tektonRunner.runTask(
                                config: config,
                                taskName: 'task-trivy-fs',
                                params: commonParams,
                                artifacts: ['trivy-fs-report.json']
                            )
                        }

                        tasks["Gitleaks Scan"] = {
                            tektonRunner.runTask(
                                config: config,
                                taskName: 'task-gitleaks',
                                params: commonParams,
                                artifacts: ['gitleaks-report.json']
                            )
                        }

                        if (config.projectType == 'backend') {
                            tasks["Bandit Scan"] = {
                                def banditParams = commonParams.clone()

                                if (config.python?.version) {
                                    banditParams.put('python-image', config.python.version)
                                }

                                tektonRunner.runTask(
                                    config: config,
                                    taskName: 'task-bandit',
                                    params: banditParams,
                                    artifacts: ['bandit-report.json']
                                )
                            }
                        }
                    } else {
                        echo "Quality Checks disabled. Skipping Sonar & Security."
                    }

                    parallel tasks
                }
            }
        }

        stage('Sonar Analysis') {
            when { expression { config.runQC == 'Yes' } }
            steps {
                script {
                    echo "Setup SonarQube Project..."
                    sonarqube.createOrUpdateProject([
                        projectName: "${config.projectName}-${config.deployEnv}",
                        sonarUserTokenCredentialId: config.sonarUserTokenCredentialId
                    ])

                    echo "[Tekton] Running Sonar Scanner..."
                    
                    def sonarParams = [
                        'git-url': "${config.gitlab.baseUrl}/${config.gitlab.sourcePath}.git",
                        'git-revision': config.gitlab?.sourceBranch ?: 'main',
                        'sonar-project-key': "${config.projectName}-${config.deployEnv}",
                        'sonar-host': env.SONAR_HOST_URL,
                        'sonar-token-secret-name': 'sonar-token-secret'
                    ]

                    withSonarQubeEnv('sonarqube-server') { 
                        tektonRunner.runTask(
                            config: config,
                            taskName: 'task-sonar-scan',
                            params: sonarParams,
                            artifacts: [ '.scannerwork/report-task.txt' ]
                        )
                    }
                }
            }
        }

        stage('Quality Gate') {
            when { expression { config.runQC == 'Yes' } }
            steps {
                script {
                    echo "Waiting for SonarQube Quality Gate..."
                    sonarqube.checkQualityGate([
                        projectName: "${config.projectName}-${config.deployEnv}",
                        sonarTokenId: config.sonarTokenId,
                        timeoutMinutes: 5
                    ])
                }
            }
        }

        stage('Build, Scan Trivy Image & Create Report') {
            steps {
                script {
                    def destImage = (config.deployRegistry == 'gitlab') 
                        ? "${config.gitlab.registryHost}/${config.gitlab.sourcePath}/${config.deployEnv}:${newVersion}"
                        : "${env.IMAGE_REGISTRY}/${config.projectName}-${config.deployEnv}:${newVersion}"

                    def cacheRepoImage = (config.deployRegistry == 'gitlab') 
                        ? "${config.gitlab.registryHost}/${config.gitlab.sourcePath}/cache"
                        : "${env.IMAGE_REGISTRY}/${config.projectName}/cache"

                    echo "[Tekton] Building Docker Image: ${destImage}"

                    def useCacheVal = (config.forceRebuild == 'Yes') ? 'false' : 'true'
                    if (useCacheVal == 'false') {
                        echo "Force Rebuild enabled: Disabling Kaniko Cache."
                    }

                    tektonRunner.runTask(
                        config: config,
                        taskName: 'task-build-scan-push',
                        params: [
                            'image-dest': destImage,
                            'cache-repo': cacheRepoImage,
                            'dockerfile': config.build?.dockerfilePath ?: 'Dockerfile',
                            'run-scan': 'No',
                            'use-cache': useCacheVal
                        ]
                    )

                    if (config.runQC == 'Yes') {
                        trivy.call([
                            imageName: destImage,
                            projectName: config.projectName,
                            severity: 'CRITICAL,HIGH,MEDIUM',
                            failOnScan: false,
                            credentialsId: env.GITLAB_DEPLOY_TOKEN_ID
                        ])
                    }

                    dockerInfo = [
                        imageTag: newVersion,
                        gitlabRegistryImage: destImage,
                        internalRegistryImage: destImage
                    ]
                }
            }
        }

        stage('Update Manifests') {
          steps {
            script {
                if (!(config.deployRegistry in ['gitlab', 'docker-registry'])) {
                  error "deployRegistry is required (got: '${config.deployRegistry}')"
                }
                if (!config.deployEnv?.trim()) {
                  error 'deployEnv is required'
                }
                def p = (env.PROJECT_TYPE == 'frontend') ? frontendPipeline : backendPipeline

                echo "Update Manifests with deployRegistry=${config.deployRegistry}, deployEnv=${config.deployEnv}, strategy=${config.deployStrategy}"

                if (config.deployStrategy == 'canary') {
                  p.updateCanaryKustomize([
                    config        : config,
                    dockerInfo    : dockerInfo,
                    deployRegistry: config.deployRegistry,
                    deployEnv     : config.deployEnv
                  ])
                } else if (config.deployStrategy == 'blue/green') {
                  p.updateBlueGreenKustomize([
                    config        : config,
                    dockerInfo    : dockerInfo,
                    deployRegistry: config.deployRegistry,
                    deployEnv     : config.deployEnv
                  ])
                } else {
                  p.updateKustomize([
                    config        : config,
                    dockerInfo    : dockerInfo,
                    deployRegistry: config.deployRegistry,
                    deployEnv     : config.deployEnv
                  ])
                }
            }
          }
        }

      stage('Create Project in ArgoCD') {
          steps {
            script {
              def manifestUrl = "${config.gitlab?.baseUrl}/${config.gitlab?.manifestPath}".toString()
              def manifestBranch = "${config.projectName}-manifest".toString()
              def deployEnv = (config.deployEnv ?: config.imageEnv)

              def argocdCredId = config.credentials?.argocd ?: 'ARGOCD_CREDENTIALS'

              timeout(time: 5, unit: 'MINUTES') {
                  argocd.call([
                      projectName: config.projectName,
                      deployEnv: deployEnv,
                      argocdCredentialsId: argocdCredId,
                      manifestRepoUrl: manifestUrl,
                      manifestBranch: manifestBranch,
                      namespace: (config.deployment?.namespace ?: 'default'),
                      autoSync: config.autoSync,
                      deployStrategy: config.deployStrategy,
                      rollout: config.rollout,
                      argocdHost: config.argocdHost
                  ])
              }
            }
          }
        }

        stage('DAST Security Scan') {
          when {
            allOf {
              expression { config.deployStrategy == 'canary'}
              expression { config.dastScan == 'Yes' }
            }
          }
          steps {
            script {
              echo "Starting DAST Scan for Canary Deployment..."

              def appName = "${config.projectName}-${config.deployEnv}"
              try {
                dastScan(config)

                if (currentBuild.result != 'FAILURE') {
                   echo "[Pipeline] DAST Passed. Promoting Rollout..."

                   withCredentials([usernamePassword(credentialsId: config.credentials?.argocd ?: 'ARGOCD_CREDENTIALS', usernameVariable: 'AU', passwordVariable: 'AP')]) {
                        def host = config.env.ARGOCD_HOST_URL.replace('https://','').replace('http://','')

                        sh """
                          set -e
                          argocd login ${host} --username \$AU --password \$AP --insecure --grpc-web

                          echo "Promoting Rollout via ArgoCD Action..."
                          argocd app actions run ${appName} resume --kind Rollout
                        """
                   }
                }
              } catch (Exception e) {
                echo "[Pipeline] DAST Failed with error: ${e.message}"
                currentBuild.result = 'FAILURE'

                echo "[Pipeline] Aborting Rollout due to Security Failure..."

                withCredentials([usernamePassword(credentialsId: config.credentials?.argocd ?: 'ARGOCD_CREDENTIALS', usernameVariable: 'AU', passwordVariable: 'AP')]) {
                     def host = config.env.ARGOCD_HOST_URL.replace('https://','').replace('http://','')

                     sh """
                        set -e
                        argocd login ${host} --username \$AU --password \$AP --insecure --grpc-web

                        echo "Aborting Rollout via ArgoCD Action..."
                        argocd app actions run ${appName} abort --kind Rollout
                     """
                }
                error("DAST Scan Failed: Pipeline Aborted")
              }
            }
          }
        }
      }

      post {
        always {
          script {
            def globs = [
              '**/coverage/**/lcov.info',
              '**/coverage.json',
              'coverage.xml',
              'reports/*.sarif',
              'bandit-report.json',
              'gitleaks-report.json',
              'semgrep-report.json',
              'reports/yarn-audit.json',
              'reports/*.txt',
              'sbom.spdx.json',
              'sbom.cyclonedx.json',
              'trivy-report.txt',
              'trivy-report.json',
              'trivy-fs-report.json',
              'trivy-image-report.json',
              'trivy-image-report.txt',
              'trivy-vulns.ndjson',
              '**/junit-*.xml',
              '**/test-report.xml',
              'zap/*.html',
              'reports/sonar-*.json',
              'reports/sonar-summary.txt',
              'reports/sonar-report.json',
              'reports/sonar-report.pretty.json',
              'reports/sonar-report.txt',
            ]

            def files = []
            globs.each { g -> files.addAll(findFiles(glob: g)*.path) }
            files = files.unique()

            if (files) {
              echo "Archiving artifacts: ${files}"
              archiveArtifacts artifacts: files.join(','), fingerprint: true
            } else {
              echo 'No artifacts found — skip archiving to avoid failure.'
            }

            withCredentials([string(credentialsId: 'DEFECTDOJO_API_KEY', variable: 'DOJO_KEY')]) {
                if (fileExists('trivy-fs-report.json')) {
                    defectDojo.importScan(fileName: 'trivy-fs-report.json', scanType: 'Trivy Scan', productName: config.projectName)
                }

                if (fileExists('trivy-image-report.json')) {
                    defectDojo.importScan(fileName: 'trivy-image-report.json', scanType: 'Trivy Scan', productName: config.projectName)
                }

                if (fileExists('bandit-report.json')) {
                    defectDojo.importScan(fileName: 'bandit-report.json', scanType: 'Bandit Scan', productName: config.projectName)
                }

                if (fileExists('gitleaks-report.json')) {
                    defectDojo.importScan(fileName: 'gitleaks-report.json', scanType: 'Gitleaks Scan', productName: config.projectName)
                }

                if (fileExists('semgrep-report.json')) {
                    defectDojo.importScan(fileName: 'semgrep-report.json', scanType: 'Semgrep JSON Report', productName: config.projectName)
                }
            }

            publishHTML(target: [
              allowMissing: true,
              alwaysLinkToLastBuild: true,
              keepAll: true,
              reportDir: 'reports',
              reportFiles: 'sonar-report.html',
              reportName: 'SonarQube Report'
            ])

            publishHTML(target: [
              allowMissing: true,
              alwaysLinkToLastBuild: true,
              keepAll: true,
              reportDir: 'zap',
              reportFiles: 'zap_report.html',
              reportName: 'OWASP ZAP Report'
            ])

            junit testResults: '**/junit-*.xml,**/test-report.xml', keepLongStdio: true, allowEmptyResults: true

            // utils.cleanupBaseImage(dockerInfo: dockerInfo)
            utils.cleanupWorkspace(
              keepCaches: ['docker', 'yarn', 'pip', 'venv','node_modules'],
              aggressive: false
            )

            echo "🧹 Cleaning up Tekton resources for Build #${env.BUILD_ID}..."
                
            withCredentials([file(credentialsId: 'kubeconfig-jenkins', variable: 'KUBE_FILE')]) {
                sh """
                    export KUBECONFIG=\$KUBE_FILE

                    kubectl delete taskrun,pod -l jenkins-build-id=${env.BUILD_ID} --wait=false --ignore-not-found
                """
            }

            def status = (currentBuild.currentResult ?: currentBuild.result ?: 'UNKNOWN')
            def imageTag  = dockerInfo?.imageTag ?: (newVersion ?: params.customVersion ?: '-')
            def imgUrl    = dockerInfo ? (
                              (config.deployRegistry == 'gitlab') ? dockerInfo.gitlabRegistryImage : dockerInfo.internalRegistryImage
                            ) : '-'

            def errMsg = ''
            try {
              errMsg = (status == 'FAILURE') ? "Failed at stage: ${env.STAGE_NAME ?: '-'}" : ''
            } catch (ignore) { }

            notifier.call([
              projectName        : config.projectName,
              imageTag           : imageTag,
              fullImageUrl       : imgUrl,
              deployEnv          : config.deployEnv,
              deployRegistry     : config.deployRegistry,

              sourceRepo         : "${config.gitlab?.baseUrl}/${config.gitlab?.sourcePath}.git",
              manifestRepo       : "${config.gitlab?.baseUrl}/${config.gitlab?.manifestPath}",
              manifestBranch     : config.gitlab?.sourceBranch,

              gitlabRegistryHost : config.gitlab?.registryHost,
              gitlabImagePath    : config.gitlab?.sourcePath,
              internalRegistry   : env.IMAGE_REGISTRY,

              runQualityChecks   : config.runQC,
              forceRebuild       : config.forceRebuild,
              argocdApp          : "${config.env.ARGOCD_HOST_URL}/applications/argocd/${config.projectName}-${config.deployEnv}",
              autoSync           : config.autoSync,
              deployStrategy     : config.deployStrategy,

              status             : status,
              errorMessage       : errMsg,
              buildUrl           : env.BUILD_URL,
              jobName            : env.JOB_NAME,
              duration           : currentBuild.durationString
          ])
        }
      }
    }
  }
}
