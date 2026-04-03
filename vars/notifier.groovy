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
    def pipelineMode    = val('pipelineMode')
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

    // ── Deploy / Build / Scan flags ──────────────────────────────────────────
    def DEPLOY_MODES = [
        'scan-build-deploy-all', 'scan-build-deploy-app', 'scan-build-deploy-cronjob',
        'build-deploy-all',      'build-deploy-app',      'build-deploy-cronjob',
        'deploy-all',            'deploy-app',             'deploy-cronjob'
    ]
    def BUILD_MODES = [
        'scan-build', 'scan-build-deploy-all', 'scan-build-deploy-app', 'scan-build-deploy-cronjob',
        'build-only', 'build-deploy-all',       'build-deploy-app',      'build-deploy-cronjob'
    ]
    def SCAN_MODES = [
        'scan-only', 'scan-build',
        'scan-build-deploy-all', 'scan-build-deploy-app', 'scan-build-deploy-cronjob'
    ]

    def didDeploy = pipelineMode in DEPLOY_MODES
    def didBuild  = pipelineMode in BUILD_MODES
    def didScan   = pipelineMode in SCAN_MODES

    def modeLabel = didScan && !didBuild && !didDeploy ? 'SCAN'
                  : !didScan && didBuild && !didDeploy ? 'BUILD'
                  : didScan && didBuild && !didDeploy  ? 'SCAN+BUILD'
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

    def DEPLOY_CRON_MODES = [
        'scan-build-deploy-all', 'scan-build-deploy-cronjob',
        'build-deploy-all',      'build-deploy-cronjob',
        'deploy-all',            'deploy-cronjob'
    ]
    def DEPLOY_APP_MODES = [
        'scan-build-deploy-all', 'scan-build-deploy-app',
        'build-deploy-all',      'build-deploy-app',
        'deploy-all',            'deploy-app'
    ]
    def deployedApp  = pipelineMode in DEPLOY_APP_MODES
    def deployedCron = pipelineMode in DEPLOY_CRON_MODES

    def deployedWhat = deployedApp && deployedCron ? 'app + cronjob'
                     : deployedApp                 ? 'app'
                     : deployedCron                ? 'cronjob'
                     : ''

    def tailMap = [
        SUCCESS             : didDeploy
                                ? "Deployed ${deployedWhat} successfully!"
                                : "${pipelineMode} completed — no deployment performed.",
        FAILURE             : 'Pipeline failed — please check logs.',
        UNSTABLE            : 'Quality gate or tests are unstable.',
        ABORTED             : 'Pipeline was aborted.',
        NOT_BUILT           : 'No build was performed.',
        SUCCESS_ABORTED     : 'Pipeline aborted mid-way after successful stage.',
        SUCCESS_FAILED_POST : 'Pipeline failed in post-deployment step.'
    ]

    def title = titleMap.get(status, 'PIPELINE STATUS ℹ️')
    def tail  = tailMap.get(status, "Pipeline finished with status: ${status}")

    echo """
${title}
---------------------------------------------
Project / Zone   : ${projectZoneName}
Service Name     : ${projectName}
Pipeline Mode    : ${pipelineMode}
Environment      : ${didDeploy ? deployEnv : 'N/A (no deploy)'}
Deploy Registry  : ${didDeploy ? deployRegistry : 'N/A'}
Version          : ${!didScan || didBuild ? imageTag : 'N/A (scan only)'}
Image Used       : ${!didScan || didBuild ? computedImage : 'N/A'}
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

    def errorLines = []
    lines.each { line ->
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

    if (!errorLines) {
        def tail = lines.takeRight(10).collect { it.replaceAll(/^\[[\d\-T:\.Z]+\]\s*/, '').trim() }.findAll { it }
        return tail.join('\n')
    }

    def result = errorLines.join('\n')
    if (result.length() > 900) {
        result = result.substring(0, 880) + '\n...(truncated)'
    }
    return result
}

def discordNotifier(Map params) {
    def credentialId = params.webhookCredentialId ?: 'DISCORD_WEBHOOK_URL'
    def scanZipPath  = params.scanZipPath ?: ''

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
    def pipelineMode    = params.pipelineMode     ?: 'build-deploy-all'
    def status          = params.status           ?: 'SUCCESS'
    def errorLogs       = params.errorLogs        ?: ''

    // ── Deploy / Build / Scan flags ──────────────────────────────────────────
    def DEPLOY_MODES = [
        'scan-build-deploy-all', 'scan-build-deploy-app', 'scan-build-deploy-cronjob',
        'build-deploy-all',      'build-deploy-app',      'build-deploy-cronjob',
        'deploy-all',            'deploy-app',             'deploy-cronjob'
    ]
    def BUILD_MODES = [
        'scan-build', 'scan-build-deploy-all', 'scan-build-deploy-app', 'scan-build-deploy-cronjob',
        'build-only', 'build-deploy-all',       'build-deploy-app',      'build-deploy-cronjob'
    ]
    def SCAN_MODES = [
        'scan-only', 'scan-build',
        'scan-build-deploy-all', 'scan-build-deploy-app', 'scan-build-deploy-cronjob'
    ]

    def didDeploy = pipelineMode in DEPLOY_MODES
    def didBuild  = pipelineMode in BUILD_MODES
    def didScan   = pipelineMode in SCAN_MODES

    // ── Suppress logic ────────────────────────────────────────────────────────
    if (status == 'NOT_BUILT') {
        echo "⏭️ NOT_BUILT — suppressing Discord."
        return
    }

    // suppress SUCCESS บน env ที่ไม่ใช่ staging/prod (dev/poc/test ไม่ส่ง alert เมื่อสำเร็จ)
    // FAILURE / UNSTABLE / ABORTED ยังส่งทุก env เพื่อให้รู้ว่า pipeline พัง
    def SILENT_ENVS = ['dev', 'poc', 'test']
    if (deployEnv in SILENT_ENVS && status == 'SUCCESS') {
        echo "⏭️ env=${deployEnv} SUCCESS — suppressing Discord (silent env)."
        return
    }

    // suppress SUCCESS ถ้าเป็น scan/build only (ไม่ deploy) และไม่ใช่ failure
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

    // ── modeLabel ─────────────────────────────────────────────────────────────
    def modeLabel = didScan && !didBuild && !didDeploy ? 'SCAN'
                  : !didScan && didBuild && !didDeploy ? 'BUILD'
                  : didScan && didBuild && !didDeploy  ? 'SCAN+BUILD'
                  : 'DEPLOYMENT'

    def syncSkipped = params.syncSkipped ?: false

    def colorCode = "15158332"
    def titleIcon = "🚨 ${modeLabel} FAILED / DEGRADED"
    def desc      = "Pipeline failed during ${modeLabel.toLowerCase()} — check Jenkins logs."

    def envLabel = "`${deployEnv.toUpperCase()}`"

    if (syncSkipped && status == 'SUCCESS') {
        colorCode = "9807270"
        titleIcon = "⏭️ DEPLOYMENT SKIPPED"
        desc      = "Sync was declined via Discord — deployment and DAST were skipped. Image was built and pushed but not deployed."
    } else if (status == 'SUCCESS') {
        colorCode = "3066993"
        titleIcon = "✅ ${modeLabel} SUCCESS!"

        def DCRON = ['scan-build-deploy-all','scan-build-deploy-cronjob','build-deploy-all','build-deploy-cronjob','deploy-all','deploy-cronjob']
        def DAPP  = ['scan-build-deploy-all','scan-build-deploy-app','build-deploy-all','build-deploy-app','deploy-all','deploy-app']
        def dApp  = pipelineMode in DAPP
        def dCron = pipelineMode in DCRON
        def what  = dApp && dCron ? 'app + cronjob' : dApp ? 'app' : dCron ? 'cronjob' : ''

        if (didDeploy && didScan && didBuild) {
            desc = "Scanned, built, and deployed **${what}** to ${envLabel} — all checks passed."
        } else if (didDeploy && didBuild) {
            desc = "Built and deployed **${what}** to ${envLabel} — security scan skipped."
        } else if (didDeploy) {
            desc = "Deployed **${what}** to ${envLabel} using image tag `${imageTag}`."
        } else if (didBuild && didScan) {
            desc = "Security scan passed and image built successfully — no deployment performed."
        } else if (didBuild) {
            desc = "Docker image built and pushed to registry — no scan or deployment performed."
        } else if (didScan) {
            desc = "Security scan completed — Gitleaks, Trivy FS, and SonarQube all passed."
        }
    } else if (status == 'SUCCESS_ABORTED') {
        colorCode = "3066993"
        titleIcon = "✅ ${modeLabel} SUCCESS 🛑 (Pipeline Aborted)"
        def ranWhat = didScan && didBuild ? 'Scan and build'
                    : didScan             ? 'Scan'
                    : didBuild            ? 'Build'
                    : 'Stage'
        desc = "${ranWhat} completed successfully but pipeline was manually aborted before finishing."
    } else if (status == 'SUCCESS_FAILED_POST') {
        colorCode = "16766720"
        titleIcon = "✅ ${modeLabel} SUCCESS ❌ (Post-step Failed)"
        desc = didDeploy
            ? "**${deployedWhat}** deployed to ${envLabel} and healthy, but a post-deployment step faile."
            : "Pipeline completed but a post-processing step failed — check Jenkins logs."
    } else if (status == 'UNSTABLE') {
        colorCode = "16766720"
        titleIcon = "⚠️ PIPELINE UNSTABLE"
        if (didScan && didDeploy) {
            desc = "Security/quality gate found issues — bypassed by user, deployment to ${envLabel} proceeded."
        } else if (didScan && didBuild) {
            desc = "Security/quality gate found issues — bypassed by user, image built but not deployed."
        } else if (didScan) {
            desc = "Security/quality gate failed — Gitleaks, Trivy, or SonarQube found issues. Gate bypassed by user."
        } else {
            desc = "Quality gate or tests are unstable — pipeline bypassed by user."
        }
    } else if (status == 'ABORTED') {
        colorCode = "9807270"
        titleIcon = "🛑 PIPELINE ABORTED"
        if (didDeploy) {
            desc = "Pipeline aborted during or after deployment to ${envLabel}."
        } else if (didBuild) {
            desc = "Pipeline aborted during the build stage — image may not have been pushed."
        } else if (didScan) {
            desc = "Pipeline aborted during the security scan stage."
        } else {
            desc = "Pipeline was manually aborted."
        }
    } else if (status == 'FAILURE') {
        if (didScan && didDeploy) {
            desc = "Pipeline failed — scan, build, or deployment to ${envLabel} encountered an error. Check scan reports and ArgoCD."
        } else if (didScan && didBuild) {
            desc = "Scan or image build failed — check scan reports or Docker build logs."
        } else if (didScan) {
            desc = "Security/quality scan failed — critical issues found in Gitleaks, Trivy, or SonarQube."
        } else if (didBuild && didDeploy) {
            desc = "Build or deployment failed — Docker push or ArgoCD sync error on ${envLabel}."
        } else if (didBuild) {
            desc = "Docker image build or push failed — check build logs for errors."
        } else if (didDeploy) {
            desc = "Deployment failed — ArgoCD sync or health check error on ${envLabel}."
        }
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

        def DEPLOY_APP_MODES = [
            'scan-build-deploy-all', 'scan-build-deploy-app',
            'build-deploy-all', 'build-deploy-app', 'deploy-all', 'deploy-app'
        ]
        def DEPLOY_CRON_MODES = [
            'scan-build-deploy-all', 'scan-build-deploy-cronjob',
            'build-deploy-all', 'build-deploy-cronjob', 'deploy-all', 'deploy-cronjob'
        ]

        if (pipelineMode in DEPLOY_APP_MODES) {
            actionLinks += " | [ArgoCD App](${argoHost}/applications/${projectName}-app-${deployEnv})"
        }
        if (pipelineMode in DEPLOY_CRON_MODES) {
            actionLinks += " | [ArgoCD CronJob](${argoHost}/applications/${projectName}-cronjob-${deployEnv})"
        }
    }

    // ── Fields ────────────────────────────────────────────────────────────────
    def fields = []
    fields << [ name: "Project / Zone",  value: "`${projectZoneName}`",        inline: true  ]
    fields << [ name: "Service",         value: "`${projectName}`",             inline: true  ]
    fields << [ name: "Pipeline Mode",   value: "`${pipelineMode}`",            inline: true  ]

    if (didDeploy) {
        fields << [ name: "Environment", value: "`${deployEnv.toUpperCase()}`", inline: true  ]
    }
    if (didBuild || pipelineMode in ['deploy-all', 'deploy-app', 'deploy-cronjob']) {
        fields << [ name: "Version",     value: "`${imageTag}`",                inline: true  ]
    }

    fields << [ name: "Commit",          value: "`${gitCommit}`",               inline: true  ]
    fields << [ name: "Duration",        value: "`${duration}`",                inline: true  ]
    fields << [ name: "Message",         value: "`${gitMsg}`",                  inline: false ]
    fields << [ name: "Links",           value: actionLinks,                     inline: false ]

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

    def hasZip = scanZipPath && fileExists(scanZipPath)

    withCredentials([string(credentialsId: credentialId, variable: 'SECURE_DISCORD_URL')]) {
        if (hasZip) {
            sh """
                curl -s \
                     -F "payload_json=\$(cat discord-payload.json)" \
                     -F "file=@${scanZipPath}" \
                     "\$SECURE_DISCORD_URL"
            """
        } else {
            sh '''
                curl -s -H "Content-Type: application/json" \
                     -X POST \
                     -d @discord-payload.json \
                     "$SECURE_DISCORD_URL"
            '''
        }
    }
}

// ══════════════════════════════════════════════════════════════════════════════
// sendScanGateToDiscord — send scan results embed + zip attachment via webhook
// Fires before the quality gate input() so the report lands in Discord first.
// ══════════════════════════════════════════════════════════════════════════════
def sendScanGateToDiscord(Map params) {
    def credentialId = params.webhookCredentialId ?: 'DISCORD_WEBHOOK_URL'
    def scanZipPath  = params.scanZipPath ?: ''

    // Only send if there is a zip — the bot embed already has all the detail.
    // This message is just the file attachment with a minimal caption.
    if (!scanZipPath || !fileExists(scanZipPath)) {
        echo '[Notifier] ℹ️ No scan zip to attach — skipping webhook send.'
        return
    }

    try {
        withCredentials([string(credentialsId: credentialId, variable: '_CHK')]) {
            if (!env._CHK) { echo '[Notifier] ⚠️ Discord webhook URL empty — scan gate webhook skipped.'; return }
        }
    } catch (Exception e) {
        echo "[Notifier] ⚠️ Discord credential '${credentialId}' not found — scan gate webhook skipped."
        return
    }

    def projectName = params.projectName ?: 'unknown'
    def deployEnv   = params.deployEnv   ?: 'unknown'
    def caption = groovy.json.JsonOutput.toJson([
        content: "📎 Scan ${projectName}-${deployEnv.toUpperCase()} report — build #${env.BUILD_NUMBER ?: '?'}"
    ])
    writeFile file: '/tmp/discord-scan-caption.json', text: caption
    withCredentials([string(credentialsId: credentialId, variable: 'SECURE_DISCORD_URL')]) {
        sh """
            curl -s \
                 -F "payload_json=\$(cat /tmp/discord-scan-caption.json)" \
                 -F "file=@${scanZipPath}" \
                 "\$SECURE_DISCORD_URL"
        """
    }
    echo '[Notifier] ✅ Scan zip attached to Discord.'
}

// ══════════════════════════════════════════════════════════════════════════════
// sendScanGatePromptToBot — POST scan gate payload to Discord bot HTTP endpoint
// Bot will post an interactive embed (Proceed Unstable / Abort) to Discord.
// Call this right before the Jenkins quality gate input() so the engineer can
// act from Discord instead of having to open Jenkins.
// ══════════════════════════════════════════════════════════════════════════════
def sendScanGatePromptToBot(Map config, Map gateResults) {
    def botUrl = (env.DISCORD_BOT_URL ?: '').trim().replaceAll('/+$', '')
    if (!botUrl) {
        echo "[Notifier] ⚠️ DISCORD_BOT_URL is not set — scan gate prompt skipped."
        return
    }

    def inputId = gateResults?.inputId ?: 'QualityGate'
    def payloadData = [
        zone_id           : config.zone        ?: 'unknown',
        job               : env.JOB_NAME       ?: 'unknown',
        build             : env.BUILD_NUMBER   ?: '?',
        input_id          : inputId,
        service           : config.projectName ?: 'unknown',
        env               : config.imageEnv    ?: config.deployEnv ?: 'unknown',
        build_url         : env.BUILD_URL      ?: '',
        gitleaks_pass     : !(gateResults?.gitleaksFailed     ?: false),
        trivy_fs_pass     : !(gateResults?.trivyFsFailed      ?: false),
        sonar_pass        : !(gateResults?.sonarFailed        ?: false),
        sonar_gate        : gateResults?.sonarGate             ?: 'N/A',
        trivy_image_failed: gateResults?.trivyImageFailed      ?: false,
        dast_failed       : gateResults?.dastFailed            ?: false,
    ]
    def payload = groovy.json.JsonOutput.toJson(payloadData)

    withCredentials([string(credentialsId: 'BOT_SECRET', variable: 'BOT_SECRET_VAL')]) {
        try {
            def headers = [
                [name: 'Content-Type', value: 'application/json'],
                [name: 'X-Bot-Secret', value: BOT_SECRET_VAL],
            ]
            def response = httpRequest(
                url             : "${botUrl}/send-scan-gate",
                httpMode        : 'POST',
                requestBody     : payload,
                customHeaders   : headers,
                timeout         : 10,
                validResponseCodes: '100:599',
                ignoreSslErrors : true,
            )
            if (response.status in (200..299)) {
                echo "[Notifier] ✅ Scan gate prompt sent to bot (HTTP ${response.status})."
            } else {
                echo "[Notifier] ⚠️ Bot returned HTTP ${response.status} — ${response.content?.take(200)}"
            }
        } catch (Exception e) {
            echo "[Notifier] ⚠️ Failed to reach Discord bot: ${e.message}"
        }
    }
}

// ══════════════════════════════════════════════════════════════════════════════
// sendSyncPromptToBot — POST sync-prompt payload to Discord bot HTTP endpoint
// Requires: DISCORD_BOT_URL env var, BOT_SECRET Jenkins credential (string)
// ══════════════════════════════════════════════════════════════════════════════
def sendSyncPromptToBot(Map config) {
    def botUrl = (env.DISCORD_BOT_URL ?: '').trim().replaceAll('/+$', '')
    if (!botUrl) {
        echo "[Notifier] ⚠️ DISCORD_BOT_URL is not set — sync prompt skipped."
        return
    }

    def payload = groovy.json.JsonOutput.toJson([
        zone_id  : config.zone        ?: 'unknown',
        job      : env.JOB_NAME       ?: 'unknown',
        build    : env.BUILD_NUMBER   ?: '?',
        input_id : 'Sync',
        service  : config.projectName ?: 'unknown',
        env      : config.imageEnv    ?: config.deployEnv ?: 'unknown',
        build_url: env.BUILD_URL      ?: '',
    ])

    withCredentials([string(credentialsId: 'BOT_SECRET', variable: 'BOT_SECRET_VAL')]) {
        try {
            def headers = [
                [name: 'Content-Type', value: 'application/json'],
                [name: 'X-Bot-Secret', value: BOT_SECRET_VAL],
            ]
            def response = httpRequest(
                url             : "${botUrl}/send-sync-prompt",
                httpMode        : 'POST',
                requestBody     : payload,
                customHeaders   : headers,
                timeout         : 10,
                validResponseCodes: '100:599',
                ignoreSslErrors : true,
            )
            if (response.status in (200..299)) {
                echo "[Notifier] ✅ Sync prompt sent to bot (HTTP ${response.status})."
            } else {
                echo "[Notifier] ⚠️ Bot returned HTTP ${response.status} — ${response.content?.take(200)}"
            }
        } catch (Exception e) {
            echo "[Notifier] ⚠️ Failed to reach Discord bot: ${e.message}"
        }
    }
}

// ══════════════════════════════════════════════════════════════════════════════
// sendSyncResultToDiscord — follow-up embed after input resolves (proceed/skip/timeout)
// ══════════════════════════════════════════════════════════════════════════════
def sendSyncResultToDiscord(Map params) {
    def credentialId   = params.webhookCredentialId ?: 'DISCORD_WEBHOOK_URL'
    def projectName    = params.projectName   ?: 'unknown'
    def deployEnv      = params.deployEnv     ?: 'unknown'
    def imageTag       = params.imageTag      ?: 'unknown'
    def result         = params.result        ?: 'skip'    // 'proceed' | 'skip' | 'timeout'
    def argoSyncStatus = params.argoSyncStatus ?: 'N/A'

    try {
        withCredentials([string(credentialsId: credentialId, variable: '_DISCORD_URL_CHECK')]) {
            if (!env._DISCORD_URL_CHECK) {
                echo '[Notifier] ⚠️ Discord webhook URL is empty — skipping sync result notification.'
                return
            }
        }
    } catch (Exception e) {
        echo "[Notifier] ⚠️ Discord credential '${credentialId}' not found — skipping sync result notification."
        return
    }

    def title, color, description
    def fields = [
        [ name: 'Service',     value: "`${projectName}`",              inline: true ],
        [ name: 'Environment', value: "`${deployEnv.toUpperCase()}`",  inline: true ],
        [ name: 'Image Tag',   value: "`${imageTag}`",                 inline: true ],
    ]

    switch (result) {
        case 'proceed':
            title       = '✅ Sync Completed'
            color       = 3066993   // green
            description = 'ArgoCD sync was approved and completed successfully.'
            fields << [ name: 'ArgoCD Sync Status', value: "`${argoSyncStatus}`", inline: true ]
            break
        case 'timeout':
            title       = '⏰ Sync Timed Out'
            color       = 16776960  // yellow
            description = 'No response after 30 minutes — deployment was skipped.'
            break
        default: // 'skip'
            title       = '⏭️ Sync Skipped'
            color       = 9807270   // gray
            description = "Manifests updated but not deployed. Image `${imageTag}` is ready in registry."
            break
    }

    def payloadMap = [
        embeds: [[
            title      : title,
            description: description,
            color      : color,
            fields     : fields,
            timestamp  : java.time.Instant.now().toString()
        ]]
    ]

    writeFile file: 'discord-sync-result.json', text: groovy.json.JsonOutput.toJson(payloadMap)
    withCredentials([string(credentialsId: credentialId, variable: 'SECURE_DISCORD_URL')]) {
        sh '''
            curl -s -H "Content-Type: application/json" \
                 -X POST \
                 -d @discord-sync-result.json \
                 "$SECURE_DISCORD_URL"
        '''
    }
    echo "[Notifier] ✅ Sync result (${result}) sent to Discord."
}

