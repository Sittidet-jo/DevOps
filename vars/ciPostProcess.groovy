// vars/ciPostProcess.groovy

import org.devops.CredentialConstants

def call(Map args = [:]) {
    def config     = args.config
    def dockerInfo = args.dockerInfo
    def newVersion = args.newVersion

    def currentStatus = currentBuild.currentResult ?: currentBuild.result ?: 'SUCCESS'

    def ranStages = []
    if (config?.doScan)   ranStages << 'Scan'
    if (config?.doBuild)  ranStages << 'Build'
    if (config?.doDeploy) ranStages << 'Deploy'
    def stagesRan = ranStages.join('+') ?: 'None'

    echo "🏁 CI Post-Process | project=${config?.projectName ?: 'unknown'} | mode=${config?.pipelineMode ?: 'unknown'} | ran=${stagesRan} | env=${config?.deployEnv ?: 'unknown'} | status=${currentStatus}"

    if (currentStatus != 'ABORTED' && currentStatus != 'NOT_BUILT') {
        try {
            archiveReports()
            publishJUnit()
            uploadToDefectDojo(config)
        } catch (e) {
            echo "⚠️ Error during reporting stages: ${e.message}"
        }
    } else {
        echo "ℹ️ Pipeline was ${currentStatus}. Skipping report processing."
    }

    sendNotification(config, dockerInfo, newVersion, currentStatus, stagesRan)

    if (dockerInfo && dockerInfo.localImage) {
        cleanupDocker(dockerInfo)
    } else {
        echo "ℹ️ No Docker image to clean up."
    }

    echo "🧹 Final workspace cleanup..."
    cleanWs()
}

private def archiveReports() {
    def globs = [
        '**/coverage/**/*.info',
        '**/coverage.json',
        'coverage.xml',
        'reports/**/*.sarif',
        'reports/gitleaks/gitleaks-report.json',
        'reports/gitleaks/gitleaks-*.pdf',
        'reports/gitleaks/gitleaks-*.docx',
        'reports/gitleaks/gitleaks-*.xlsx',
        'reports/yarn-audit.json',
        'reports/trivy/fs/trivy-fs-report.json',
        'reports/trivy/fs/trivy-fs-report.txt',
        'reports/trivy/fs/trivy-*.pdf',
        'reports/trivy/fs/trivy-*.docx',
        'reports/trivy/fs/trivy-*.xlsx',
        'reports/trivy/image/trivy-image-report.json',
        'reports/trivy/image/trivy-image-report.txt',
        'reports/trivy/image/trivy-*.pdf',
        'reports/trivy/image/trivy-*.docx',
        'reports/trivy/image/trivy-*.xlsx',
        'reports/zap/zap_report.html',
        'reports/zap/zap_report.xml',
        'reports/zap/zap_report.json',
        'reports/zap/zap-*.pdf',
        'reports/zap/zap-*.docx',
        'reports/zap/zap-*.xlsx',
        'reports/sonarqube/sonar-*.json',
        'reports/sonarqube/sonar-*.txt',
        'reports/**/*.pdf',
        'reports/**/*.docx',
        'reports/**/*.xlsx',
        'reports/**/*.html',
        'reports/**/*.md',
        '**/junit-*.xml',
        '**/test-report.xml',
        '*.log'
    ]
    echo "📦 Archiving build artifacts..."
    archiveArtifacts artifacts: globs.join(','), allowEmptyArchive: true, fingerprint: true
}

private def publishJUnit() {
    junit testResults: '**/junit-*.xml,**/test-report.xml',
          keepLongStdio: true,
          allowEmptyResults: true
}

private def uploadToDefectDojo(Map config) {
    if (!config) return
    withCredentials([string(credentialsId: 'DEFECTDOJO_API_KEY', variable: 'DOJO_KEY')]) {
        def upload = { String fileName, String scanType ->
            if (!fileExists(fileName)) return
            echo "📤 [DefectDojo] Uploading ${scanType}..."
            try {
                timeout(time: 5, unit: 'MINUTES') {
                    defectDojo.importScan(
                        apiKey        : env.DOJO_KEY,
                        fileName      : fileName,
                        scanType      : scanType,
                        productName   : config.projectName,
                        engagementName: "Build #${env.BUILD_NUMBER}"
                    )
                }
            } catch (e) {
                echo "⚠️ [DefectDojo] Failed ${scanType}: ${e.message}"
            }
        }
        upload('reports/trivy/image/trivy-image-report.json', 'Trivy Scan')
        upload('reports/trivy/fs/trivy-fs-report.json',       'Trivy Scan')
        upload('reports/gitleaks/gitleaks-report.json',        'Gitleaks Scan')
        upload('reports/zap/zap_report.xml',                   'ZAP Scan')
        upload('reports/sonarqube/sonar-report.json',          'SonarQube Scan')
    }
}

private def cleanupDocker(def dockerInfo) {
    echo '🧹 Cleaning up Docker Images...'
    myDocker.cleanupBaseImage(dockerInfo: dockerInfo)
}

private def sendNotification(Map config, def dockerInfo, def newVersion, def status, String stagesRan) {
    if (!config) return
    def imageTag = dockerInfo?.imageTag ?: (newVersion ?: '-')
    def imgUrl   = dockerInfo?.gitlabRegistryImage ?: dockerInfo?.localImage ?: '-'

    def errorLogs = ''
    if (status != 'SUCCESS') {
        try {
            def rawLogs = currentBuild.rawBuild
                ?.getLog(200)
                ?.findAll { line ->
                    (line =~ /(?i)(error|exception|failed|fatal|stderr|FAIL)/) &&
                    !(line =~ /(?i)(No such image|cleanup|Error\s*:\s*null|Specified HTML directory|No test report files were found)/)
                }
                ?.join('\n') ?: ''
            // เพิ่ม context บอก mode และ stage ที่รัน
            def modeCtx = "[Mode: ${config.pipelineMode ?: 'unknown'} | Ran: ${stagesRan}]"
            errorLogs = rawLogs ? "${modeCtx}\n${rawLogs}" : "${modeCtx}\nPipeline failed. Check Jenkins logs for details."
        } catch (ignore) {
            errorLogs = "Could not retrieve logs."
        }
    } else {
        def didDeploy = config.pipelineMode in ['full', 'deploy-only']
        errorLogs = didDeploy ? 'Deployed successfully without issues.' : "Mode: ${config.pipelineMode} — ${stagesRan} completed successfully. No deployment performed."
    }

    notifier.call([
        projectZoneName    : config.projectZoneName,
        projectName  : config.projectName,
        imageTag     : imageTag,
        fullImageUrl : imgUrl,
        deployEnv    : config.deployEnv,
        pipelineMode : config.pipelineMode ?: 'full',
        status       : status,
        buildUrl     : env.BUILD_URL,
        jobName      : env.JOB_NAME,
        duration     : currentBuild.durationString
    ])

    notifier.discordNotifier([
        projectZoneName    : config.projectZoneName,
        projectName        : config.projectName,
        deployEnv          : config.deployEnv,
        imageTag           : imageTag,
        pipelineMode       : config.pipelineMode ?: 'full',
        status             : status,
        errorLogs          : errorLogs,
        webhookCredentialId: config.credentials?.discord ?: 'DISCORD_WEBHOOK_URL'
    ])
}