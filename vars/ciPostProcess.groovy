// vars/ciPostProcess.groovy

def call(Map args = [:]) {
    def config      = args.config
    def dockerInfo  = args.dockerInfo
    def newVersion  = args.newVersion
    def syncSkipped = args.syncSkipped ?: false
    def scanZipPath = args.scanZipPath ?: null

    def currentStatus = currentBuild.currentResult ?: currentBuild.result ?: 'SUCCESS'

    def ranStages = []
    if (config?.doScan)                                         ranStages << 'Scan'
    if (config?.doBuild)                                        ranStages << 'Build'
    if (config?.doDeploy && config?.deployCronJobs == 'Yes')    ranStages << 'Deploy(api+cronjob)'
    else if (config?.doDeploy)                                  ranStages << 'Deploy(api)'
    else if (config?.doCronOnly)                                ranStages << 'Deploy(cronjob)'
    def stagesRan = ranStages.join('+') ?: 'None'

    echo "🏁 CI Post-Process | project=${config?.projectName ?: 'unknown'} | mode=${config?.pipelineMode ?: 'unknown'} | ran=${stagesRan} | env=${config?.deployEnv ?: 'unknown'} | status=${currentStatus}"

    if (currentStatus != 'ABORTED' && currentStatus != 'NOT_BUILT') {
        try {
            archiveReports()
            publishJUnit()
        } catch (e) {
            echo "⚠️ Error during reporting stages: ${e.message}"
        }
    } else {
        echo "ℹ️ Pipeline was ${currentStatus}. Skipping report processing."
    }

    sendNotification(config, dockerInfo, newVersion, currentStatus, stagesRan, syncSkipped, scanZipPath)

    if (dockerInfo && dockerInfo.localImage) {
        cleanupDocker(dockerInfo)
    } else {
        echo "ℹ️ No Docker image to clean up."
    }

    echo "🧹 Final workspace cleanup..."
    try {
        cleanWs()
    } catch (Exception e) {
        echo "⚠️ cleanWs skipped — no workspace context (pipeline was aborted before agent allocation)."
    }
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


private def cleanupDocker(def dockerInfo) {
    echo '🧹 Cleaning up Docker Images...'
    imageBuilder.cleanupBaseImage(dockerInfo: dockerInfo)
}

private def sendNotification(Map config, def dockerInfo, def newVersion, def status, String stagesRan, boolean syncSkipped = false, String existingScanZip = null) {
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
            def modeCtx = "[Mode: ${config.pipelineMode ?: 'unknown'} | Ran: ${stagesRan}]"
            errorLogs = rawLogs ? "${modeCtx}\n${rawLogs}" : "${modeCtx}\nPipeline failed. Check Jenkins logs for details."
        } catch (ignore) {
            errorLogs = "Could not retrieve logs."
        }
    }

    notifier.call([
        projectZoneName: config.projectZoneName,
        projectName    : config.projectName,
        imageTag       : imageTag,
        fullImageUrl   : imgUrl,
        deployEnv      : config.deployEnv,
        pipelineMode   : config.pipelineMode ?: 'build-deploy-all',
        status         : status,
        buildUrl       : env.BUILD_URL,
        jobName        : env.JOB_NAME,
        duration       : currentBuild.durationString
    ])

    // Always create a fresh full zip in post — gate zips (sast/image) may not include all reports
    // (e.g. sast zip lacks trivy image reports which are generated after the build stage)
    def scanZipPath = null
    if (config?.doScan) {
        if (existingScanZip) {
            echo "ℹ️ Gate zip already sent during pipeline (${existingScanZip}) — also sending full post zip."
        }
        try {
            def zipName   = "scan-reports-all-${config.projectName}-${config.deployEnv}-${env.BUILD_NUMBER}.zip"
            def zipScript = libraryResource('scripts/zip_scan_reports.sh')
            writeFile file: '/tmp/zip_scan_reports.sh', text: zipScript
            def zipStatus = sh(script: "bash /tmp/zip_scan_reports.sh '${zipName}'", returnStatus: true)
            if (zipStatus == 0) scanZipPath = zipName
        } catch (e) {
            echo "⚠️ Scan zip creation failed: ${e.message}"
        }
    }

    notifier.discordNotifier([
        projectZoneName    : config.projectZoneName,
        projectName        : config.projectName,
        deployEnv          : config.deployEnv,
        imageTag           : imageTag,
        pipelineMode       : config.pipelineMode ?: 'build-deploy-all',
        status             : status,
        errorLogs          : errorLogs,
        webhookCredentialId: config.credentials?.discord ?: 'DISCORD_WEBHOOK_URL',
        scanZipPath        : scanZipPath,
        syncSkipped        : syncSkipped
    ])
}