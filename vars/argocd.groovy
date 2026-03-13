import org.devops.CredentialConstants

// ══════════════════════════════════════════════════════════════════════════════
// ArgoCD — Register Repo + Create/Update App + Sync
// ══════════════════════════════════════════════════════════════════════════════

def call(Map config = [:]) {
    // ── Resolve deployEnv — guard ต้องไม่เป็น "Default" หรือ blank ──────────
    def deployEnv = config.deployEnv?.toString()?.trim()
    if (!deployEnv || deployEnv == 'Default') {
        error("[ArgoCD] deployEnv is '${deployEnv}' — ConfigParser must resolve it before calling argocd.call()")
    }

    def appName        = "${config.projectName}-${deployEnv}"
    def argoCredId     = config.argocdCredentialsId  ?: CredentialConstants.ARGOCD
    def gitlabCredId   = config.gitlabCredentialsId  ?: CredentialConstants.GITLAB_DEPLOY
    def repoUrl        = config.manifestRepoUrl
    def manifestBranch = config.manifestBranch       ?: "${config.projectName}-manifest"
    // default path = overlays/<deployEnv>  (Groovy variable ไม่ใช่ shell var)
    def manifestPath   = config.manifestPath         ?: "overlays/${deployEnv}"
    def namespace      = config.namespace            ?: 'default'
    def autoSync       = config.autoSync             != false   // default true
    def isCanary       = (config.deployStrategy == 'canary' || config.rollout?.enabled == true)
    def argoHost       = (env.ARGOCD_HOST_URL ?: 'argocd.example.com')
                           .replace('https://', '').replace('http://', '')

    if (!repoUrl) {
        error("[ArgoCD] manifestRepoUrl is required but was not provided.")
    }

    withCredentials([
        usernamePassword(credentialsId: argoCredId,   usernameVariable: 'ARGO_USER',   passwordVariable: 'ARGO_PASS'),
        usernamePassword(credentialsId: gitlabCredId, usernameVariable: 'GITLAB_USER', passwordVariable: 'GITLAB_PASS')
    ]) {

        // ── 1. Login ────────────────────────────────────────────────────────
        sh """
            argocd login ${argoHost} \\
                --username \$ARGO_USER \\
                --password \$ARGO_PASS \\
                --insecure \\
                --grpc-web
        """

        // ── 2. Register Repo (upsert — ทำซ้ำได้ไม่ error) ──────────────────
        echo "[ArgoCD] Registering repo: ${repoUrl}"
        sh """
            argocd repo add ${repoUrl} \\
                --username \$GITLAB_USER \\
                --password \$GITLAB_PASS \\
                --name ${appName} \\
                --upsert \\
                --insecure-skip-server-verification
        """

        // ── 3. Create / Update App ──────────────────────────────────────────
        echo "[ArgoCD] Creating/updating app: ${appName}"

        def syncPolicy = autoSync
            ? "--sync-policy automated --auto-prune --self-heal"
            : "--sync-policy none"

        sh """
            argocd app create ${appName} \\
                --repo ${repoUrl} \\
                --path ${manifestPath} \\
                --dest-server https://kubernetes.default.svc \\
                --dest-namespace ${namespace} \\
                --revision ${manifestBranch} \\
                --project default \\
                ${syncPolicy} \\
                --upsert
        """

        // ── 4. Sync & Wait ──────────────────────────────────────────────────
        echo "[ArgoCD] Syncing app: ${appName}"
        sh "argocd app sync ${appName} --timeout 120 || true"

        if (isCanary) {
            echo "[ArgoCD] Canary deployment — waiting for sync only (app will pause at 0%)..."
            sh """
                argocd app wait ${appName} \
                    --timeout 180 \
                    --sync
            """
            echo "[ArgoCD] ✅ App '${appName}' synced. Canary paused at 0% — DAST will resume."
        } else {
            sh """
                argocd app wait ${appName} \
                    --timeout 180 \
                    --health \
                    --sync
            """
            echo "[ArgoCD] ✅ App '${appName}' synced and healthy."
        }
    }
}

// ══════════════════════════════════════════════════════════════════════════════
// actionRollout — ใช้กับ Argo Rollouts (canary/bluegreen)
// ══════════════════════════════════════════════════════════════════════════════
def actionRollout(Map config = [:]) {
    def appName    = config.appName
    def action     = config.action      // "resume" | "abort" | "retry"
    def credId     = config.credentialsId ?: CredentialConstants.ARGOCD
    def argoHost   = (env.ARGOCD_HOST_URL ?: 'argocd.example.com')
                       .replace('https://', '').replace('http://', '')

    withCredentials([usernamePassword(
        credentialsId: credId,
        usernameVariable: 'ARGO_USER',
        passwordVariable: 'ARGO_PASS'
    )]) {
        sh """
            argocd login ${argoHost} \\
                --username \$ARGO_USER \\
                --password \$ARGO_PASS \\
                --insecure \\
                --grpc-web

            argocd app actions run ${appName} ${action} \\
                --kind Rollout \\
                --grpc-web
        """
    }
}