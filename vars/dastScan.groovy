// vars/dastScan.groovy

def call(Map config = [:]) {
    if (!config) {
        echo '[DAST] No config provided, skip DAST.'
        return
    }

    def appName   = "${config.projectName}-${config.deployEnv}"
    def isBackend = (config.projectType == 'backend')

    // ArgoCD Check Logic
    def argoHostRaw = (config.argocdHost ?: env.ARGOCD_HOST_URL ?: '').trim()
    if (!argoHostRaw) error "[DAST] ARGOCD host is empty"
    def argoServer = argoHostRaw.replace('https://', '').replace('http://', '')
    def argoIpOnly = argoServer.split(':')[0] 
    def argoCredId = (config.credentials?.argocd ?: 'ARGOCD_CREDENTIALS')

    echo "[DAST] Checking ArgoCD health for application: ${appName}"

    withCredentials([usernamePassword(credentialsId: argoCredId, usernameVariable: 'ARGOCD_USER', passwordVariable: 'ARGOCD_PASS')]) {
        sh "argocd login ${argoServer} --username \$ARGOCD_USER --password \$ARGOCD_PASS --insecure --grpc-web"
        echo "[DAST] Waiting for Application to reach 'Suspended' state (Timeout: 5min)..."

        timeout(time: 5, unit: 'MINUTES') {
            waitUntil(initialRecurrencePeriod: 15000) {
                def currentStatus = sh(script: "argocd app get ${appName} -o json | jq -r '.status.health.status'", returnStdout: true).trim()
                echo "[DAST] Current Health Status: ${currentStatus}"

                if (currentStatus == 'Degraded') {
                    echo "[DAST] Detected 'Degraded'. Retrying..."
                    sh "argocd app actions run ${appName} retry --kind Rollout || true" 
                    return false
                }
                if (currentStatus == 'Suspended') {
                    echo "[DAST] Application is Suspended. Ready to scan!"
                    return true
                }
                return false
            }
        }
    }

    // Scan Logic
    echo "[DAST] Starting DAST Scan Process (Kubernetes Pod)..."

    def baseNodePort = (config.nodePort ?: config.deployment?.nodePort) as Integer
    def canaryNodePort = baseNodePort + 10
    def scheme = (config?.dast?.scheme ?: 'http')
    def targetUrl = "${scheme}://${argoIpOnly}:${canaryNodePort}"
    echo "[DAST] Target URL: ${targetUrl}"

    def zapWorkDir = "${env.WORKSPACE}/zap"
    sh "mkdir -p ${zapWorkDir}"

    def podName = "zap-scanner-${UUID.randomUUID().toString().take(5)}"
    def reportFilename = "zap_report.html"
    int zapStatus = 0
    boolean isPodFailed = false

    withCredentials([file(credentialsId: 'kubeconfig-jenkins', variable: 'KUBE_FILE')]) {
        script {
            try {
                env.KUBECONFIG = env.KUBE_FILE

                def podOverrides = """
                {
                  "spec": {
                    "containers": [
                      {
                        "name": "${podName}",
                        "image": "ghcr.io/zaproxy/zaproxy:stable",
                        "command": ["/bin/sh", "-c", "sleep 3600"],
                        "volumeMounts": [
                          {
                            "name": "zap-work-volume",
                            "mountPath": "/zap/wrk"
                          }
                        ]
                      }
                    ],
                    "volumes": [
                      {
                        "name": "zap-work-volume",
                        "emptyDir": {}
                      }
                    ]
                  }
                }
                """.trim()

                echo "[DAST] Spawning ZAP Pod with Volume Mount: ${podName}..."
                sh "kubectl run ${podName} --image=ghcr.io/zaproxy/zaproxy:stable --restart=Never --overrides='${podOverrides}'"

                echo "[DAST] Waiting for ZAP Pod to be Ready (Timeout 300s)..."
                sh "kubectl wait --for=condition=Ready pod/${podName} --timeout=300s"

                def scanCmd = ""
                boolean apiSpecEnabled = (config?.apiSpec?.enabled in [true, 'true', 'Yes'])

                if (isBackend && apiSpecEnabled) {
                    reportFilename = "zap_api_report.html"
                    def apiSpecFmt  = (config?.apiSpec?.format ?: 'openapi')
                    def repoFilePath = (config?.apiSpec?.path ?: 'openapi.json').replaceFirst('^/', '') 

                    if (isBackend && apiSpecEnabled) {
                        echo "[DAST] Copying API Spec to Pod..."
                        sh "kubectl cp ${repoFilePath} ${podName}:/zap/wrk/openapi.json"
                    }

                    scanCmd = "zap-api-scan.py -t /zap/wrk/openapi.json -f ${apiSpecFmt} -T ${targetUrl} -r ${reportFilename} -x zap_report.xml"
                } else {
                    reportFilename = "zap_report.html"
                    def webPath = (config?.dast?.path ?: '/')
                    def fullWebUrl = "${targetUrl}${webPath}"

                    scanCmd = "zap-baseline.py -t ${fullWebUrl} -j -m 5 -r ${reportFilename} -x zap_report.xml"
                }

                echo "[DAST] Executing Scan inside Pod..."
                zapStatus = sh(
                    script: "kubectl exec ${podName} -- ${scanCmd}", 
                    returnStatus: true
                )

                echo "[DAST] Retrieving reports from Pod..."
                try {
                    sh "kubectl cp ${podName}:/zap/wrk/${reportFilename} ${zapWorkDir}/${reportFilename}"
                    sh "kubectl cp ${podName}:/zap/wrk/zap_report.xml ${zapWorkDir}/zap_report.xml"
                } catch (e) {
                    echo "[DAST][WARN] Could not retrieve reports: ${e.message}"
                }

            } catch (Exception e) {
                echo "[DAST][ERROR] Critical infrastructure error: ${e.message}"
                isPodFailed = true
            } finally {
                echo "[DAST] Cleaning up Pod..."
                sh "kubectl delete pod ${podName} --force --grace-period=0 --ignore-not-found"
            }
        }
    }

    if (isPodFailed) {
        error "[DAST] Pipeline Aborted: Failed to start DAST Scan Pod (Check logs/timeouts)"
    }

    echo "[DAST] Final ZAP Exit Code: ${zapStatus}"

    def absReportPath = "${zapWorkDir}/${reportFilename}"
    if (fileExists(absReportPath)) {
        echo "[DAST] Report generated at: ${absReportPath}"
        archiveArtifacts artifacts: "zap/${reportFilename}, zap/zap_report.xml", fingerprint: true
    } else {
        error "[DAST] Pipeline Aborted: No report file generated."
    }

    // Post-Process Report
    if (fileExists(absReportPath)) {
        echo "[DAST] Report generated at: ${absReportPath}"
        // Archive
        archiveArtifacts artifacts: "zap/${reportFilename}, zap/zap_report.xml", fingerprint: true
    } else {
        echo "[DAST][ERROR] ❌ Report file NOT found. Scan might have crashed."
    }

    if (zapStatus != 0) {
        echo "[DAST][WARN] ZAP found issues (Code: ${zapStatus}). Marking UNSTABLE."
        currentBuild.result = 'UNSTABLE'
    }

    withCredentials([string(credentialsId: 'DEFECTDOJO_API_KEY', variable: 'DOJO_KEY')]) {
        defectDojo.importScan(
            fileName: "${zapWorkDir}/zap_report.xml",
            scanType: 'ZAP Scan',
            productName: config.projectName,
            engagementName: "Run #${env.BUILD_NUMBER}"
        )
    }
}