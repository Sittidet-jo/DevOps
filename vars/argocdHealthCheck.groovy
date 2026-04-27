// vars/argocdHealthCheck.groovy

def call(Map config, String currentImageTag) {
    def appsToCheck = []

    if (config.doDeploy == true) {
        appsToCheck << [
            name   : "${config.projectName}-app-${config.deployEnv}",
            isBatch: false
        ]
    }
    if (config.deployCronJobs == 'Yes' || config.doCronOnly == true) {
        appsToCheck << [
            name   : "${config.projectName}-cronjob-${config.deployEnv}",
            isBatch: true
        ]
    }

    if (appsToCheck.isEmpty()) {
        echo "⏭️ [HealthCheck] No apps to check for mode: ${config.pipelineMode}"
        return
    }

    def rawHost = env.ARGOCD_HOST_URL ?: error('[ArgoCD] ARGOCD_HOST_URL environment variable is not set')
    def host    = rawHost.replace('https://', '').replace('http://', '')
    def credId  = config.credentials?.argocd ?: 'ARGOCD_CREDENTIALS'

    withCredentials([usernamePassword(
        credentialsId: credId,
        usernameVariable: 'AU',
        passwordVariable: 'AP'
    )]) {
        sh """
            set -e
            argocd login ${host} --username \$AU --password \$AP --insecure --grpc-web
        """

        appsToCheck.each { app ->
            def appName    = app.name
            def isBatch    = app.isBatch
            def deployStatus = 'SUCCESS'

            echo "⏳ Waiting for ArgoCD App '${appName}'${isBatch ? ' (batch — checking sync only)' : ''}..."

            try {
                if (isBatch) {
                    sh """
                        set -e
                        argocd app wait ${appName} --sync --timeout 120
                    """
                } else {
                    sh """
                        set -e
                        argocd app wait ${appName} --health --timeout 300
                    """
                }
            } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException abortErr) {
                deployStatus = 'ABORTED'
                echo "🛑 Pipeline was aborted by user."
            } catch (Exception waitErr) {
                deployStatus = 'FAILURE'
                echo "❌ ArgoCD Health Check Failed for '${appName}': ${waitErr.message ?: 'Unknown Error'}"
            }

            if (deployStatus == 'FAILURE') {
                if (config.deployStrategy == 'canary' && !app.isBatch) {
                    echo "⚠️  Aborting canary rollout for '${appName}'..."
                    sh "argocd app actions run ${appName} abort --kind Rollout --grpc-web || true"
                }
                error("Pipeline failed during ArgoCD Health Check for '${appName}'.")
            } else if (deployStatus == 'ABORTED') {
                error("Pipeline was aborted.")
            } else {
                echo "✅ '${appName}' is ${isBatch ? 'Synced' : 'Healthy'}!"
            }
        }
    }

    echo "✅ All ArgoCD apps are ready! [image: ${currentImageTag}]"
}