def importScan(Map config = [:]) {
    def dojoUrl = env.DEFECTDOJO_URL ?: ''
    def fileName       = config.fileName
    def scanType       = config.scanType
    def productName    = (config.productName ?: "unknown-project").toLowerCase()
    def engagementName = config.engagementName ?: "Run #${env.BUILD_NUMBER}"

    if (!fileExists(fileName)) {
        echo "[DefectDojo] ❌ Warning: File ${fileName} not found. Skipping upload."
        return
    }

    echo "[DefectDojo] Uploading ${fileName} (${scanType}) to ${productName}..."

    sh """
        curl -X POST "${dojoUrl}/api/v2/import-scan/" \
        -H "Authorization: Token \$DOJO_KEY" \
        -F "file=@${fileName}" \
        -F "scan_type=${scanType}" \
        -F "product_name=${productName}" \
        -F "engagement_name=${engagementName}" \
        -F "product_type_name=Research and Development" \
        -F "auto_create_context=true" \
        -F "active=true" \
        -F "verified=true" \
        -F "minimum_severity=Low" \
        -F "close_old_findings=true" \
        -F "close_old_findings_product_scope=true" \
        -F "deduplication_on_engagement=true" \
        -F "test_title=${scanType}"
    """
}