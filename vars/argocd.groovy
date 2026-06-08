import org.devops.CredentialConstants

/**
 * Centralized login helper to handle logins consistently and securely.
 */
// ARGO_USER and ARGO_PASS must already be bound by a withCredentials block in the caller.
def argocdLogin(String host) {
    def cleanHost = host.replace('https://', '').replace('http://', '').trim()
    echo "[ArgoCD] Attempting login to ${cleanHost}..."
    withEnv(["TEMP_ARGO_HOST=${cleanHost}"]) {
        retry(3) {
            sh '''#!/bin/bash
                argocd login "$TEMP_ARGO_HOST" \
                    --username "$ARGO_USER" \
                    --password "$ARGO_PASS" \
                    --insecure \
                    --grpc-web \
                    --header "Connection: close" || (sleep 5 && exit 1)
            '''
        }
    }
}

// ══════════════════════════════════════════════════════════════════════════════
// ArgoCD — Register Repo + Create/Update App + Sync
// ══════════════════════════════════════════════════════════════════════════════

def call(Map config = [:]) {
    def deployEnv = config.deployEnv?.toString()?.trim()
    if (!deployEnv || deployEnv == 'Default') {
        error("[ArgoCD] deployEnv is '${deployEnv}' — ConfigParser must resolve it before calling argocd.call()")
    }

    def argoCredId     = config.argocdCredentialsId ?: CredentialConstants.ARGOCD
    def gitlabCredId   = config.gitlabCredentialsId ?: CredentialConstants.GITLAB_DEPLOY
    def repoUrl        = config.manifestRepoUrl
    def manifestBranch = config.manifestBranch      ?: "${config.projectName}-manifest"
    def namespace      = config.namespace           ?: 'default'
    def autoSync       = config.autoSync             == 'Yes'
    def skipSync       = config.skipSync            == true
    def isCanary       = (config.deployStrategy == 'canary' || config.rollout?.enabled == true)
    def argoHost       = (env.ARGOCD_HOST_URL ?: error('[ArgoCD] ARGOCD_HOST_URL environment variable is not set'))
                           .replace('https://', '').replace('http://', '')

    if (!repoUrl) {
        error("[ArgoCD] manifestRepoUrl is required but was not provided.")
    }

    // ── กำหนด apps ที่ต้อง sync ตาม mode ─────────────────────────────────────
    boolean syncApi    = config.doDeploy == true
    boolean syncCron   = (config.deployCronJobs == 'Yes') || (config.doCronOnly == true)

    def apps = []
    if (syncApi) {
        apps << [
            name: "${config.projectName}-app-${deployEnv}",
            path: "overlays/${deployEnv}/app",
        ]
    }
    if (syncCron) {
        apps << [
            name: "${config.projectName}-cronjob-${deployEnv}",
            path: "overlays/${deployEnv}/cronjob",
        ]
    }

    if (apps.isEmpty()) {
        error("[ArgoCD] ไม่มี app ที่ต้อง sync — ตรวจสอบ doDeploy และ deployCronJobs")
    }

    withCredentials([
        usernamePassword(credentialsId: argoCredId,   usernameVariable: 'ARGO_USER',   passwordVariable: 'ARGO_PASS'),
        usernamePassword(credentialsId: gitlabCredId, usernameVariable: 'GITLAB_USER', passwordVariable: 'GITLAB_PASS')
    ]) {
        // ── 1. Login ────────────────────────────────────────────────────────
        argocdLogin(argoHost)

        // ── 2. Register Repo  ──────────────────
        echo "[ArgoCD] Registering repo: ${repoUrl}"
        sh """
            argocd repo add ${repoUrl} \\
                --username \$GITLAB_USER \\
                --password \$GITLAB_PASS \\
                --upsert \\
                --insecure-skip-server-verification
        """

        // ── 3. Create / Update / Sync  ────────────────────────────
        def syncPolicy = autoSync
            ? "--sync-policy automated --auto-prune --self-heal"
            : "--sync-policy none"

        apps.each { app ->
            echo "[ArgoCD] Creating/updating app: ${app.name} (path: ${app.path})"
            sh """
                argocd app create ${app.name} \\
                    --repo ${repoUrl} \\
                    --path ${app.path} \\
                    --dest-server https://kubernetes.default.svc \\
                    --dest-namespace ${namespace} \\
                    --revision ${manifestBranch} \\
                    --project default \\
                    ${syncPolicy} \\
                    --upsert
            """

            // When HPA or KEDA manages replicas, ArgoCD self-heal would fight the autoscaler by
            // resetting spec.replicas back to the git value every time the scaler changes it.
            // ignoreDifferences tells ArgoCD to skip spec.replicas in diff/sync calculations,
            // and RespectIgnoreDifferences=true makes self-heal honour that exclusion.
            boolean hasAutoscaler = config.scalingStrategy in ['hpa', 'keda']
            if (hasAutoscaler && !app.name.contains('-cronjob-')) {
                def resourceKind  = isCanary ? 'Rollout' : 'Deployment'
                def resourceGroup = isCanary ? 'argoproj.io' : 'apps'
                echo "[ArgoCD] Autoscaler (${config.scalingStrategy}) active — configuring ignoreDifferences for ${resourceKind}/spec.replicas"
                sh "argocd app set ${app.name} --sync-option RespectIgnoreDifferences=true"
                sh """argocd app patch ${app.name} --type merge --patch '{"spec":{"ignoreDifferences":[{"group":"${resourceGroup}","kind":"${resourceKind}","jsonPointers":["/spec/replicas"]}]}}'"""
            }

            if (skipSync) {
                echo "[ArgoCD] ⏭️ ${app.name} — sync deferred (autoSync=false)."
            } else {
                echo "[ArgoCD] Refreshing ${app.name} to fetch latest git revision..."
                sh "argocd app get ${app.name} --refresh > /dev/null"

                if (autoSync) {
                    echo "[ArgoCD] ${app.name} — auto-sync enabled, waiting for ArgoCD to sync new revision..."
                    sh "argocd app wait ${app.name} --operation --timeout 120 || true"
                } else {
                    echo "[ArgoCD] Syncing app: ${app.name}"
                    sh "argocd app sync ${app.name} --timeout 120"
                }

                if (isCanary && app.name.contains('-app-')) {
                    echo "[ArgoCD] Canary — waiting for sync only (will pause at 0%)..."
                    sh "argocd app wait ${app.name} --timeout 180 --sync"
                    echo "[ArgoCD] ✅ ${app.name} synced. Canary paused at 0% — DAST will resume."
                } else {
                    sh "argocd app wait ${app.name} --timeout 180 --health --sync"
                    echo "[ArgoCD] ✅ ${app.name} synced and healthy."
                }
            }
        }
    }
}

// ══════════════════════════════════════════════════════════════════════════════
// syncAndGetStatus — on-demand sync + status check in one login session
// ══════════════════════════════════════════════════════════════════════════════
def syncAndGetStatus(Map config = [:]) {
    def appName  = config.appName  ?: error('[ArgoCD] syncAndGetStatus: appName is required')
    def credId   = config.credentialsId ?: CredentialConstants.ARGOCD
    def argoHost = (env.ARGOCD_HOST_URL ?: error('[ArgoCD] ARGOCD_HOST_URL environment variable is not set'))
                     .replace('https://', '').replace('http://', '')

    def syncStatus = 'Unknown'
    withCredentials([usernamePassword(
        credentialsId: credId,
        usernameVariable: 'ARGO_USER',
        passwordVariable: 'ARGO_PASS'
    )]) {
        argocdLogin(argoHost)

        sh "argocd app sync ${appName} --timeout 120"
        sh "argocd app wait ${appName} --timeout 180 --sync"

        syncStatus = sh(
            script: """
                argocd app get ${appName} --output json | \\
                    python3 -c "import sys,json; print(json.load(sys.stdin)['status']['sync']['status'])"
            """,
            returnStdout: true
        ).trim()
    }
    echo "[ArgoCD] ✅ ${appName} synced. Sync status: ${syncStatus}"
    return syncStatus
}

// ══════════════════════════════════════════════════════════════════════════════
// actionRollout — Rollouts (canary/bluegreen)
// ══════════════════════════════════════════════════════════════════════════════
def actionRollout(Map config = [:]) {
    def appName  = config.appName
    def action   = config.action   // "resume" | "abort" | "retry"
    def credId   = config.credentialsId ?: CredentialConstants.ARGOCD
    def argoHost = (env.ARGOCD_HOST_URL ?: error('[ArgoCD] ARGOCD_HOST_URL environment variable is not set'))
                     .replace('https://', '').replace('http://', '')

    withCredentials([usernamePassword(
        credentialsId: credId,
        usernameVariable: 'ARGO_USER',
        passwordVariable: 'ARGO_PASS'
    )]) {
        argocdLogin(argoHost)

        sh """
            argocd app actions run ${appName} ${action} \\
                --kind Rollout \\
                --grpc-web
        """
    }
}
