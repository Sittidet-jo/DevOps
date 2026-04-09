// vars/notifier.groovy

def call(Map config) {
    def val = { k, fb = '-' ->
        def x = config[k]
        (x != null && x.toString().trim()) ? x : fb
    }

    def projectZoneName = val('projectZoneName', 'Unknown Project')
    def projectName     = val('projectName', 'Unknown Service')
    def imageTag        = val('imageTag')
    def fullImageUrl    = val('fullImageUrl')
    def deployRegistry  = val('deployRegistry')
    def deployEnv       = (config.deployEnv ?: config.imageEnv ?: '-')
    def pipelineMode    = val('pipelineMode', 'full')
    def sourceRepo      = val('sourceRepo')
    def manifestRepo    = val('manifestRepo')
    def manifestBranch  = val('manifestBranch')
    def argocdApp       = val('argocdApp')
    def autoSync        = val('autoSync')
    def forceRebuild    = val('forceRebuild')
    def status          = (config.status ?: 'UNKNOWN').toString().trim()
    def errorMessage    = val('errorMessage')
    def buildUrl        = val('buildUrl')
    def jobName         = val('jobName')
    def duration        = val('duration')

    def internalRegistry   = val('internalRegistry')
    def gitlabRegistryHost = val('gitlabRegistryHost')
    def gitlabImagePath    = val('gitlabImagePath')

    def computedImage = '-'
    if (fullImageUrl != '-') {
        computedImage = fullImageUrl
    } else if (deployRegistry == 'gitlab' && gitlabRegistryHost != '-' && gitlabImagePath != '-') {
        computedImage = "${gitlabRegistryHost}/${gitlabImagePath}/${deployEnv}:${imageTag}"
    } else if (internalRegistry != '-' && projectName != '-') {
        computedImage = "${internalRegistry}/${projectName}/${deployEnv}:${imageTag}"
    }

    def modeLabel = pipelineMode == 'scan-only'  ? 'SCAN'
                  : pipelineMode == 'build-only'  ? 'BUILD'
                  : pipelineMode == 'scan-build'  ? 'SCAN+BUILD'
                  : 'DEPLOYMENT'

    def titleMap = [
        SUCCESS             : "${modeLabel} SUCCESS ✅",
        FAILURE             : "${modeLabel} FAILED ❌",
        UNSTABLE            : 'PIPELINE UNSTABLE ⚠️',
        ABORTED             : 'PIPELINE ABORTED 🛑',
        NOT_BUILT           : 'PIPELINE SKIPPED ⏭️',
        SUCCESS_ABORTED     : "${modeLabel} SUCCESS ✅ (Pipeline Aborted 🛑)",
        SUCCESS_FAILED_POST : "${modeLabel} SUCCESS ✅ (Post-deploy Failed ❌)"
    ]
    def tailMap = [
        SUCCESS             : pipelineMode in ['full', 'deploy-only']
                                ? 'Pipeline completed successfully!'
                                : "${pipelineMode} completed — no deployment performed.",
        FAILURE             : 'Pipeline failed — please check logs.',
        UNSTABLE            : 'Quality gate or tests are unstable.',
        ABORTED             : 'Pipeline was aborted.',
        NOT_BUILT           : 'No build was performed.',
        SUCCESS_ABORTED     : 'Pipeline aborted mid-way after successful stage.',
        SUCCESS_FAILED_POST : 'Pipeline failed in post-deployment step.'
    ]

    def title    = titleMap.get(status, 'PIPELINE STATUS ℹ️')
    def tail     = tailMap.get(status, "Pipeline finished with status: ${status}")
    def didDeploy = pipelineMode in ['full', 'deploy-only']

    echo """
${title}
---------------------------------------------
Project / Zone   : ${projectZoneName}
Service Name     : ${projectName}
Pipeline Mode    : ${pipelineMode}
Environment      : ${didDeploy ? deployEnv : 'N/A (no deploy)'}
Deploy Registry  : ${didDeploy ? deployRegistry : 'N/A'}
Version          : ${pipelineMode != 'scan-only' ? imageTag : 'N/A (scan only)'}
Image Used       : ${pipelineMode != 'scan-only' ? computedImage : 'N/A'}
Force Rebuild    : ${forceRebuild == 'Yes' ? 'Yes (no-cache)' : 'No (cache)'}
Source Repo      : ${sourceRepo}
Manifest Repo    : ${didDeploy ? manifestRepo : 'N/A'}
Manifest Ref     : ${didDeploy ? manifestBranch : 'N/A'}
ArgoCD App       : ${didDeploy ? argocdApp : 'N/A'}
Auto Sync        : ${didDeploy ? autoSync : 'N/A'}
---------------------------------------------
Job              : ${jobName}
Build URL        : ${buildUrl}
Duration         : ${duration}
Status           : ${status}
${errorMessage != '-' ? "Error            : ${errorMessage}\n" : ''}
${tail}
"""
}

// ── Extract error lines ที่สำคัญออกจาก raw log ──────────────────────────────
@NonCPS
static String extractKeyErrorLines(String rawLog) {
    if (!rawLog) return ''

    def lines = rawLog.split('\n').toList()

    // pattern ที่ถือว่าเป็น error สำคัญ (เรียงตามความสำคัญ)
    def errorPatterns = [
        /(?i)ERROR:/,
        /(?i)FATAL/,
        /(?i)Exception:/,
        /(?i)failed to/,
        /(?i)server misbehaving/,
        /(?i)dial tcp/,
        /(?i)exit code [^0]/,
        /(?i)No such file/,
        /(?i)Permission denied/,
        /(?i)Cannot connect/,
        /(?i)refused/,
        /(?i)timed? ?out/,
        /(?i)Stage ".+" skipped due to earlier failure/,
    ]

    // เก็บ error lines แรกที่เจอ (max 8 lines)
    def errorLines = []
    lines.each { line ->
        // ตัด timestamp prefix [2026-03-13T07:44:56.749Z]
        def cleanLine = line.replaceAll(/^\[[\d\-T:\.Z]+\]\s*/, '').trim()
        if (!cleanLine) return
        if (errorLines.size() >= 8) return

        for (def pattern : errorPatterns) {
            if (cleanLine =~ pattern) {
                errorLines << cleanLine
                break
            }
        }
    }

    // ถ้าหา error ไม่เจอ fallback เป็น 10 lines สุดท้าย (ไม่ truncate กลางประโยค)
    if (!errorLines) {
        def tail = lines.takeRight(10).collect { it.replaceAll(/^\[[\d\-T:\.Z]+\]\s*/, '').trim() }.findAll { it }
        return tail.join('\n')
    }

    def result = errorLines.join('\n')
    // Discord field limit 1024 chars
    if (result.length() > 900) {
        result = result.substring(0, 880) + '\n...(truncated)'
    }
    return result
}

def discordNotifier(Map params) {
    def credentialId = params.webhookCredentialId ?: 'DISCORD_WEBHOOK_URL'

    // ── Credential check ─────────────────────────────────────────────────────
    try {
        withCredentials([string(credentialsId: credentialId, variable: '_DISCORD_URL_CHECK')]) {
            if (!env._DISCORD_URL_CHECK) {
                echo "[Notifier] ⚠️ Discord webhook URL is empty — skipping."
                return
            }
        }
    } catch (Exception e) {
        echo "[Notifier] ⚠️ Discord credential '${credentialId}' not found — skipping."
        return
    }

    def projectZoneName = params.projectZoneName ?: 'Unknown Project'
    def projectName     = params.projectName     ?: 'Unknown Service'
    def deployEnv       = params.deployEnv       ?: 'unknown'
    def imageTag        = params.imageTag         ?: 'latest'
    def pipelineMode    = params.pipelineMode     ?: 'full'
    def status          = params.status           ?: 'SUCCESS'
    def errorLogs       = params.errorLogs        ?: ''

    def didDeploy = pipelineMode in ['full', 'deploy-only']
    def didBuild  = pipelineMode in ['full', 'scan-build', 'build-only']
    def didScan   = pipelineMode in ['full', 'scan-only', 'scan-build']

    // ── Suppress logic ────────────────────────────────────────────────────────
    if (status == 'NOT_BUILT') {
        echo "⏭️ NOT_BUILT — suppressing Discord."
        return
    }

    if (status == 'SUCCESS' && !didDeploy) {
        echo "⏭️ mode=${pipelineMode} SUCCESS (no deploy) — suppressing Discord."
        return
    }

    if (status == 'SUCCESS' && didDeploy) {
        def isManual = false
        try { isManual = currentBuild.rawBuild.getCauses().any { it.class.toString().contains('UserIdCause') } } catch (ignore) {}

        def gitMsg = '-'
        try { gitMsg = sh(script: 'git log --grep="\\[skip ci\\]" --invert-grep -1 --pretty=%B | head -n 1', returnStdout: true).trim() } catch (ignore) {}

        def isImportantCommit = gitMsg.matches("^(?i)(feat|fix|perf|release|hotfix|revert)(\\(.*\\))?:.*")
        if (!isManual && !isImportantCommit) {
            echo "⏭️ SUCCESS minor commit '${gitMsg}' non-manual — suppressing Discord."
            return
        }
    }

    // ── Title / Description / Color ──────────────────────────────────────────
    def modeLabel = pipelineMode == 'scan-only'  ? 'SCAN'
                  : pipelineMode == 'build-only'  ? 'BUILD'
                  : pipelineMode == 'scan-build'  ? 'SCAN+BUILD'
                  : 'DEPLOYMENT'

    def colorCode = "15158332"
    def titleIcon = "🚨 ${modeLabel} FAILED / DEGRADED"
    def desc      = "Pipeline failed during ${modeLabel.toLowerCase()} — check Jenkins logs."

    if (status == 'SUCCESS') {
        colorCode = "3066993"
        titleIcon = "✅ ${modeLabel} SUCCESS!"
        desc = didDeploy
            ? "The application has been successfully deployed and is running optimally."
            : "${pipelineMode} completed successfully. No deployment was performed."
    } else if (status == 'SUCCESS_ABORTED') {
        colorCode = "3066993"
        titleIcon = "✅ ${modeLabel} SUCCESS 🛑 (Pipeline Aborted)"
        desc = "Stage completed successfully but pipeline was manually aborted mid-way."
    } else if (status == 'SUCCESS_FAILED_POST') {
        colorCode = "16766720"
        titleIcon = "✅ ${modeLabel} SUCCESS ❌ (Post-step Failed)"
        desc = didDeploy
            ? "App is deployed and healthy, but a post-deployment step failed."
            : "Stage completed but a post-step failed."
    } else if (status == 'UNSTABLE') {
        colorCode = "16766720"
        titleIcon = "⚠️ PIPELINE UNSTABLE"
        desc = "Quality gate or security scan failed — pipeline bypassed by user."
    } else if (status == 'ABORTED') {
        colorCode = "9807270"
        titleIcon = "🛑 PIPELINE ABORTED"
        desc = "Pipeline was manually aborted."
    } else if (status == 'FAILURE') {
        desc = didScan && !didDeploy
            ? "Security/quality scan stage failed. Review scan reports."
            : didBuild && !didDeploy
            ? "Docker build/push failed. Review build logs."
            : "Pipeline failed during ${modeLabel.toLowerCase()} — check Jenkins logs."
    }

    // ── Git info ──────────────────────────────────────────────────────────────
    def gitCommit = '-'
    def gitMsg    = '-'
    try { gitCommit = sh(script: 'git log --grep="\\[skip ci\\]" --invert-grep -1 --format="%h"', returnStdout: true).trim() } catch (ignore) {}
    try { gitMsg    = sh(script: 'git log --grep="\\[skip ci\\]" --invert-grep -1 --pretty=%B | head -n 1', returnStdout: true).trim() } catch (ignore) {}

    // ── Links ─────────────────────────────────────────────────────────────────
    def duration    = currentBuild.durationString?.replace(' and counting', '') ?: 'N/A'
    def jenkinsLink = "[Jenkins](${env.BUILD_URL})"
    def actionLinks = jenkinsLink

    if (didDeploy) {
        def argoHost = (env.ARGOCD_HOST_URL ?: 'http://argocd.example.com').trim()
        if (!argoHost.startsWith('http')) argoHost = "http://${argoHost}"
        actionLinks += " | [ArgoCD](${argoHost}/applications/${projectName}-${deployEnv})"
    }

    // ── Fields ────────────────────────────────────────────────────────────────
    def fields = []

    fields << [ name: "Project / Zone",  value: "`${projectZoneName}`",         inline: true ]
    fields << [ name: "Service",         value: "`${projectName}`",              inline: true ]
    fields << [ name: "Pipeline Mode",   value: "`${pipelineMode}`",             inline: true ]

    if (didDeploy) {
        fields << [ name: "Environment", value: "`${deployEnv.toUpperCase()}`",  inline: true ]
    }

    if (didBuild || pipelineMode == 'deploy-only') {
        fields << [ name: "Version",     value: "`${imageTag}`",                 inline: true ]
    }

    fields << [ name: "Commit",          value: "`${gitCommit}`",                inline: true ]
    fields << [ name: "Duration",        value: "`${duration}`",                 inline: true ]
    fields << [ name: "Message",         value: "`${gitMsg}`",                   inline: false ]
    fields << [ name: "Links",           value: actionLinks,                      inline: false ]

    // ── Error log — extract เฉพาะ error lines สำคัญ ──────────────────────────
    if (status != 'SUCCESS' && errorLogs) {
        def cleanLogs = extractKeyErrorLines(errorLogs)
        if (cleanLogs) {
            fields << [ name: "Logs / Context", value: "```text\n${cleanLogs}\n```", inline: false ]
        }
    }

    // ── Build payload ─────────────────────────────────────────────────────────
    def payloadMap = [
        embeds: [[
            title      : titleIcon,
            description: desc,
            color      : colorCode.toInteger(),
            fields     : fields,
            footer     : [ text: "Jenkins & ArgoCD | mode: ${pipelineMode}" ],
            timestamp  : java.time.Instant.now().toString()
        ]]
    ]

    writeFile file: 'discord-payload.json', text: groovy.json.JsonOutput.toJson(payloadMap)

    withCredentials([string(credentialsId: credentialId, variable: 'SECURE_DISCORD_URL')]) {
        sh '''
            curl -s -H "Content-Type: application/json" \
                 -X POST \
                 -d @discord-payload.json \
                 "$SECURE_DISCORD_URL"
        '''
    }
}