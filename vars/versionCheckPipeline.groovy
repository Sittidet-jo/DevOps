// vars/versionCheckPipeline.groovy
//
// Scheduled pipeline that checks installed tool versions against latest
// GitHub releases and sends a Discord alert when tools are outdated.
//
// Schedule:
//   - Every Monday 09:00  → Security tools (Trivy)
//   - 1st of every month  → All tools (Security + DevOps)
//
// Usage in Jenkinsfile:
//   versionCheckPipeline(
//       discordWebhookCredentialId: 'DISCORD_WEBHOOK_URL',
//       zone: 'central',
//   )

def call(Map config = [:]) {
    def discordCredId = config.discordWebhookCredentialId ?: 'DISCORD_WEBHOOK_URL'
    def zone          = config.zone ?: 'unknown'

    pipeline {
        agent any

        triggers {
            cron('H 9 * * 1\nH 9 1 * *')   // Monday = security check; 1st of month = full check
        }

        options {
            disableConcurrentBuilds()
            timeout(time: 10, unit: 'MINUTES')
            timestamps()
        }

        stages {
            stage('Check Tool Versions') {
                steps {
                    script {
                        // Determine which tool groups to check
                        def dayOfMonth = Calendar.getInstance().get(Calendar.DAY_OF_MONTH)
                        def isFullCheck = (dayOfMonth == 1)
                        echo "[VersionCheck] Mode: ${isFullCheck ? 'Full (all tools)' : 'Security only (Trivy)'}"

                        // Write + run the version check script
                        def scriptContent = libraryResource('scripts/check_tool_versions.sh')
                        writeFile file: '/tmp/check_tool_versions.sh', text: scriptContent
                        sh 'chmod +x /tmp/check_tool_versions.sh'

                        def jsonOutput = sh(
                            script: '/tmp/check_tool_versions.sh 2>/dev/null || true',
                            returnStdout: true
                        ).trim().readLines().last()  // last line = JSON (script may echo debug)

                        def report = readJSON text: jsonOutput

                        // Collect outdated tools per group
                        def outdatedSecurity = report.security.findAll { it.outdated }
                        def outdatedDevops   = isFullCheck ? report.devops.findAll { it.outdated } : []
                        def hasOutdated      = outdatedSecurity || outdatedDevops

                        if (!hasOutdated) {
                            echo '[VersionCheck] ✅ All tools are up to date.'
                            currentBuild.description = '✅ All up to date'
                            return
                        }

                        // Build summary for build description
                        def allOutdated = outdatedSecurity + outdatedDevops
                        currentBuild.description = "⚠️ ${allOutdated.size()} outdated: ${allOutdated.collect { it.name }.join(', ')}"
                        echo "[VersionCheck] ⚠️ Outdated: ${currentBuild.description}"

                        // Send Discord notification
                        sendVersionAlert(
                            credId          : discordCredId,
                            zone            : zone,
                            outdatedSecurity: outdatedSecurity,
                            outdatedDevops  : outdatedDevops,
                            isFullCheck     : isFullCheck,
                        )
                    }
                }
            }
        }

        post {
            failure {
                echo '[VersionCheck] Script failed — check GitHub API availability or tool installation.'
            }
        }
    }
}

// ── Discord notification ───────────────────────────────────────────────────────

private def sendVersionAlert(Map args) {
    def fields = []

    if (args.outdatedSecurity) {
        def lines = args.outdatedSecurity.collect { t ->
            "🔴 **${t.name}**: `${t.installed}` → `${t.latest}`"
        }.join('\n')
        fields << [name: '🛡️ Security Tools', value: lines, inline: false]
    }

    if (args.outdatedDevops) {
        def lines = args.outdatedDevops.collect { t ->
            "🟡 **${t.name}**: `${t.installed}` → `${t.latest}`"
        }.join('\n')
        fields << [name: '🔧 DevOps Tools', value: lines, inline: false]
    }

    fields << [
        name : 'ขั้นตอนถัดไป',
        value: 'แก้ `group_vars/jenkins_servers.yaml` แล้วรัน Ansible เพื่อ rebuild image',
        inline: false,
    ]

    def checkType = args.isFullCheck ? 'Full Check (Security + DevOps)' : 'Security Check (Trivy)'
    def payload = groovy.json.JsonOutput.toJson([
        embeds: [[
            title      : "⚠️ Tool Version Alert — ${args.zone?.toUpperCase()}",
            description: "พบ tool ที่มี version ใหม่ [${checkType}]",
            color      : 16744272,  // orange
            fields     : fields,
            timestamp  : java.time.Instant.now().toString(),
            footer     : [text: "Jenkins • Build #${env.BUILD_NUMBER}"],
        ]]
    ])

    writeFile file: 'version-alert.json', text: payload
    withCredentials([string(credentialsId: args.credId, variable: 'DISCORD_URL')]) {
        sh '''
            curl -s --retry 3 --retry-delay 5 \
                 -H "Content-Type: application/json" \
                 -X POST \
                 -d @version-alert.json \
                 "$DISCORD_URL"
        '''
    }
    echo '[VersionCheck] ✅ Discord alert sent.'
}
