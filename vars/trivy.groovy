def call(Map config) {
    def imageName     = config.imageName      ?: error('imageName is required')
    def defaultName   = env.JOB_NAME ? env.JOB_NAME.split('/')[-1] : 'unknown-project' 
    def projectName   = config.projectName    ?: defaultName
    
    def severity      = config.severity       ?: 'CRITICAL,HIGH,MEDIUM'
    def failOnScan    = (config.failOnScan    != null) ? config.failOnScan : false
    def ignoreUnfixed = (config.ignoreUnfixed != null) ? config.ignoreUnfixed : true
    def timeout       = config.timeout        ?: '10m'
    def credentialsId = config.credentialsId  ?: 'GITLAB_CREDENTIALS'

    def cleanImageName    = imageName.trim().replaceAll(/^"|"$/, '')
    def ignoreUnfixedFlag = ignoreUnfixed ? '--ignore-unfixed' : ''

    echo "[Trivy Scan] Processing image: ${cleanImageName}"

    withCredentials([usernamePassword(credentialsId: credentialsId, 
                                     usernameVariable: 'TRIVY_USERNAME', 
                                     passwordVariable: 'TRIVY_PASSWORD')]) {
        sh """#!/bin/bash
            set -e

            echo "[Trivy] Generating Table Report -> trivy-image-report.txt"
            trivy image \\
                --severity ${severity} \\
                --timeout ${timeout} \\
                ${ignoreUnfixedFlag} \\
                "${cleanImageName}" > trivy-image-report.txt || true

            cat trivy-image-report.txt

            echo "[Trivy] Generating JSON Report -> trivy-image-report.json"
            trivy image \\
                --severity ${severity} \\
                --timeout ${timeout} \\
                ${ignoreUnfixedFlag} \\
                --format json \\
                -o trivy-image-report.json \\
                "${cleanImageName}"

            if command -v jq >/dev/null 2>&1; then
              jq -c '.Results[].Vulnerabilities // [] | .[] | {PkgName, VulnerabilityID, Severity}' trivy-image-report.json > trivy-vulns.ndjson || true
            fi
        """
    }

    if (fileExists('trivy-image-report.json')) {
        def critical = sh(script: "jq '[.Results[].Vulnerabilities // []] | flatten | map(select(.Severity==\"CRITICAL\")) | length' trivy-image-report.json", returnStdout: true).trim() as Integer
        def high     = sh(script: "jq '[.Results[].Vulnerabilities // []] | flatten | map(select(.Severity==\"HIGH\")) | length' trivy-image-report.json", returnStdout: true).trim() as Integer
        def medium   = sh(script: "jq '[.Results[].Vulnerabilities // []] | flatten | map(select(.Severity==\"MEDIUM\")) | length' trivy-image-report.json", returnStdout: true).trim() as Integer
        def low      = sh(script: "jq '[.Results[].Vulnerabilities // []] | flatten | map(select(.Severity==\"LOW\")) | length' trivy-image-report.json", returnStdout: true).trim() as Integer
        def total    = critical + high + medium + low

        echo "📊 Trivy Summary: Total=${total} (CRITICAL: ${critical}, HIGH: ${high}, MEDIUM: ${medium}, LOW: ${low})"

        archiveArtifacts artifacts: 'trivy-image-report.txt, trivy-image-report.json, trivy-vulns.ndjson', 
                         allowEmptyArchive: true, 
                         fingerprint: true

        withCredentials([string(credentialsId: 'DEFECTDOJO_API_KEY', variable: 'DOJO_KEY')]) {
            try {
                defectDojo.importScan(
                    fileName: 'trivy-image-report.json',
                    scanType: 'Trivy Scan',
                    productName: projectName,
                    engagementName: "Run #${env.BUILD_NUMBER}"
                )
            } catch (Exception e) {
                echo "[WARN] Failed to upload to DefectDojo: ${e.message}"
            }
        }

        if (total > 0) {
            if (failOnScan) {
                error "❌ Trivy found ${total} vulnerabilities. Stopping pipeline."
            } else {
                echo "⚠️ Trivy found vulnerabilities, marking build as UNSTABLE."
                currentBuild.result = 'UNSTABLE'
            }
        }
    }
}