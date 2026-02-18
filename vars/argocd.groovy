// vars/argocd.groovy

def call(Map config) {
  config.projectName       = config.projectName ?: error('projectName is required for ArgoCD deployment')
  config.deployEnv         = config.deployEnv   ?: error('deployEnv is required for ArgoCD deployment')
  config.argocdHost        = config.argocdHost  ?: env.ARGOCD_HOST_URL ?: org.devops.Constants.FALLBACK_ARGOCD_HOST_URL
  config.argocdCredentialsId = config.argocdCredentialsId ?: error('argocdCredentialsId is required')

  config.projectName = config.projectName.toString().toLowerCase().replaceAll('_', '-')
  config.deployEnv = config.deployEnv.toString().toLowerCase().replaceAll('_', '-')
  config.namespace = (config.namespace ?: 'default').toString().toLowerCase().replaceAll('_', '-')

  if (!config.manifestRepoUrl) {
    if (!config.gitlab?.baseUrl || !config.gitlab?.manifestPath) {
      error('manifestRepoUrl is required (or provide gitlab.baseUrl + gitlab.manifestPath)')
    }
    config.manifestRepoUrl = "${config.gitlab.baseUrl}/${config.gitlab.manifestPath}".toString()
  }
  
  if (!config.manifestRepoUrl.toString().endsWith('.git')) {
      config.manifestRepoUrl = config.manifestRepoUrl.toString() + '.git'
  }

  if (!config.manifestBranch) {
    config.manifestBranch = (config.gitlab?.sourceBranch ?: 'main')
  }

  config.manifestBranch = config.manifestBranch.toString()

  def manifestPath = "overlays/${config.deployEnv}"
  config.autoSync  = (config.autoSync ?: 'No')
  config.syncTimeoutSeconds = (config.syncTimeoutSeconds ?: 300)

  def appName = "${config.projectName}-${config.deployEnv}"

  echo "🔗 ArgoCD URL: http://${config.argocdHost}"
  echo "Deploying to ArgoCD for application: ${appName}"
  echo "Repo=${config.manifestRepoUrl}, Rev=${config.manifestBranch}, Path=${manifestPath}"

  withCredentials([usernamePassword(credentialsId: config.argocdCredentialsId, usernameVariable: 'ARGOCD_USER', passwordVariable: 'ARGOCD_PASS')]) {
    sh """
      set -e
      export APP_NAME=${appName}

      argocd login ${config.argocdHost} --username \$ARGOCD_USER --password \$ARGOCD_PASS --insecure

      echo "Checking ArgoCD application '\$APP_NAME'..."
      if ! argocd app get \$APP_NAME > /dev/null 2>&1; then
        echo "ArgoCD application '\$APP_NAME' does not exist. Creating it..."
        argocd app create \$APP_NAME \\
          --repo '${config.manifestRepoUrl}' \\
          --revision '${config.manifestBranch}' \\
          --path '${manifestPath}' \\
          --dest-server https://kubernetes.default.svc \\
          --dest-namespace '${config.namespace}' \\
          --upsert \\
          --sync-policy none \\
          --sync-option CreateNamespace=true
      else
        echo "ArgoCD application '\$APP_NAME' already exists. Ensuring source is up-to-date."
        argocd app set \$APP_NAME \\
          --repo '${config.manifestRepoUrl}' \\
          --revision '${config.manifestBranch}' \\
          --path '${manifestPath}'
      fi
    """

    if (config.autoSync == 'Yes') {
      echo "Automatically syncing ArgoCD application: ${appName}"

      def isCanaryManual = (
          (config.deployStrategy == 'canary') &&
          (config.rollout?.enabled == true) &&
          (config.rollout?.autoPromotionEnabled == false)
      )

      if (isCanaryManual) {
          sh "argocd app sync ${appName} --prune --async"
          echo '[INFO] Canary (manual promotion): synced with --prune --async; pipeline will NOT wait for health.'
      } else {
          sh "argocd app sync ${appName} --prune"

          def waitCmd = "argocd app wait ${appName} --health --timeout ${config.syncTimeoutSeconds}"

          if (config.deployEnv == 'prd') {
              echo "[INFO] Waiting ArgoCD app (strict) for env=${config.deployEnv}"
              sh waitCmd
          } else {
              echo "[INFO] Waiting ArgoCD app (soft) for env=${config.deployEnv}"
              def status = sh(script: waitCmd, returnStatus: true)
              if (status != 0) {
                  echo "[WARN] ArgoCD app '${appName}' is not healthy within ${config.syncTimeoutSeconds}s (env=${config.deployEnv}), but pipeline will continue."
                  currentBuild.result = 'UNSTABLE'
              }
          }
      }
    }
  }
}
