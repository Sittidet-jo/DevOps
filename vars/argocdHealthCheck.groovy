// vars/argocdHealthCheck.groovy

def call(Map config, String currentImageTag) {
    def appName = "${config.projectName}-${config.deployEnv}"
    def deployStatus = 'SUCCESS'

    echo "⏳ Waiting for ArgoCD App '${appName}' to reach 100% Healthy..."

    try {
        withCredentials([usernamePassword(credentialsId: config.credentials?.argocd ?: 'ARGOCD_CREDENTIALS', usernameVariable: 'AU', passwordVariable: 'AP')]) {
            def rawHost = env.ARGOCD_HOST_URL ?: 'argocd.example.com'
            def host = rawHost.replace('https://','').replace('http://','')

            sh """
            set -e
            echo "🔗 Logging into ArgoCD at ${host}..."
            argocd login ${host} --username \$AU --password \$AP --insecure --grpc-web

            echo "⏱️ Waiting 10 seconds for Kubernetes to register changes..."
            sleep 10

            echo "🩺 Checking health status for ${appName}..."
            argocd app wait ${appName} --health --timeout 300
            """
        }
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException abortErr) {
        deployStatus = 'ABORTED'
        echo "🛑 Pipeline was aborted by user."
    } catch (Exception waitErr) {
        deployStatus = 'FAILURE'
        echo "❌ ArgoCD Health Check Failed: ${waitErr.message ?: 'Unknown Error'}"
    }

    if (deployStatus == 'FAILURE') {
        error("Pipeline failed during ArgoCD Health Check. Please check ArgoCD UI.")
    } else if (deployStatus == 'ABORTED') {
        error("Pipeline was aborted.")
    } else {
        echo "✅ ArgoCD App is 100% Healthy!"
    }
}