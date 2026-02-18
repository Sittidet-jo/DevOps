def setupTemplates(Map config = [:]) {
    def tpl = new tektonTemplates()

    def buildMem = config.build?.buildMemory ? config.build.buildMemory.replace('g', 'Gi') : '2Gi'

    writeFile file: 'task-frontend-install.yaml', text: tpl.getFrontendInstallTask(buildMem)
    writeFile file: 'task-backend-install.yaml', text: tpl.getBackendInstallTask()
    writeFile file: 'task-frontend.yaml', text: tpl.getFrontendTask()
    writeFile file: 'task-backend.yaml', text: tpl.getBackendTask()
    writeFile file: 'task-build-scan.yaml', text: tpl.getBuildScanTask()
    writeFile file: 'task-sonar.yaml', text: tpl.getSonarTask()
    writeFile file: 'task-trivy-fs.yaml', text: tpl.getTrivyFsTask()
    writeFile file: 'task-gitleaks.yaml', text: tpl.getGitleaksTask()
    writeFile file: 'task-bandit.yaml', text: tpl.getBanditTask()
    writeFile file: 'task-semgrep.yaml', text: tpl.getSemgrepTask()
    writeFile file: 'pvc.yaml', text: tpl.getPvcTemplate()

    def registryHost = config.gitlab?.registryHost ?: 'skywalker.inet.co.th:5050'
    def gitCredId = config.credentials?.gitlab ?: 'GITLAB_CREDENTIALS'
    def sonarTokenId = config.sonarTokenId ?: 'SONAR_TOKEN_ENV'
    def frontendEnvId = config.credentials?.frontend_env

    def credsList = [
        usernamePassword(credentialsId: gitCredId, usernameVariable: 'GIT_USER', passwordVariable: 'GIT_PASS'),
        string(credentialsId: sonarTokenId, variable: 'SONAR_VAL'),
        file(credentialsId: 'kubeconfig-jenkins', variable: 'KUBE_FILE')
    ]

    if (frontendEnvId) {
        credsList.add(file(credentialsId: frontendEnvId, variable: 'ENV_FILE'))
    }

    withCredentials(credsList) {
        script {
             sh """
                export KUBECONFIG=\$KUBE_FILE

                # --- 1. Git Auth ---
                kubectl create secret generic git-auth \\
                    --from-literal=username="\$GIT_USER" \\
                    --from-literal=password="\$GIT_PASS" \\
                    --dry-run=client -o yaml | kubectl apply -f -

                # --- 2. Registry Auth (ใช้ค่าจาก Config แล้ว!) ---
                kubectl create secret docker-registry registry-auth \\
                    --docker-server="${registryHost}" \\
                    --docker-username="\$GIT_USER" \\
                    --docker-password="\$GIT_PASS" \\
                    --dry-run=client -o yaml | kubectl apply -f -

                # Patch ServiceAccount
                kubectl patch serviceaccount default -p '{"imagePullSecrets": [{"name": "registry-auth"}]}'

                # --- 3. Sonar Token ---
                kubectl create secret generic sonar-token-secret \\
                    --from-literal=token="\$SONAR_VAL" \\
                    --dry-run=client -o yaml | kubectl apply -f -
            """

            if (frontendEnvId) {
                sh """
                    export KUBECONFIG=\$KUBE_FILE
                    kubectl create secret generic frontend-env \\
                        --from-file=.env=\$ENV_FILE \\
                        --dry-run=client -o yaml | kubectl apply -f -
                """
                echo "✅ Created 'frontend-env' secret."
            }

            sh """
                export KUBECONFIG=\$KUBE_FILE
                echo "Applying all Tekton Tasks..."
                kubectl apply -f pvc.yaml
                kubectl apply -f task-frontend-install.yaml
                kubectl apply -f task-backend-install.yaml
                kubectl apply -f task-frontend.yaml
                kubectl apply -f task-backend.yaml
                kubectl apply -f task-build-scan.yaml
                kubectl apply -f task-sonar.yaml
                kubectl apply -f task-trivy-fs.yaml
                kubectl apply -f task-gitleaks.yaml
                kubectl apply -f task-bandit.yaml
                kubectl apply -f task-semgrep.yaml
            """
        }
    }
}

// -----------------------------------------------------------
// Run Task Function
// -----------------------------------------------------------
def runTask(Map args) {
    def taskName = args.taskName
    def params   = args.params ?: [:]
    def config = args.config ?: [:]
    def artifactsToFetch = args.artifacts ?: []
    def pvcName = 'tekton-workspace-pvc'
    def subPath = config.projectName ?: 'default-project'
    def uniqueId = UUID.randomUUID().toString().take(5)
    def runName = "${taskName}-run-${uniqueId}"
    def helperPodName = "helper-${uniqueId}"
    def buildId = env.BUILD_ID ?: "unknown"

    def paramStr = params.collect { k, v -> "- name: ${k}\n      value: \"${v}\"" }.join('\n    ')

    if (config.python?.version) {
        params['python-image'] = config.python.version.replace('python', 'python:')
    }
    
    if (config.python?.unitTestCmd && taskName.contains('test')) {
        params['test-cmd'] = config.python.unitTestCmd
    }

    if (config.node?.version) {
        def img = config.node.version.contains(':') ? config.node.version : config.node.version.replace('node', 'node:')
        params['node-image'] = img
    }

    if (config.build?.buildMemory) {
        if (taskName.contains("install") || taskName.contains("test") || taskName.contains("build")) {
             params['memory-limit'] = config.build.buildMemory
        }
    }

    def taskYaml = """
apiVersion: tekton.dev/v1beta1
kind: TaskRun
metadata:
  name: ${runName}
  labels:
    jenkins-build-id: "${buildId}"
    created-by: "jenkins-pipeline"
spec:
  taskRef:
    name: ${taskName}
  workspaces:
    - name: source
      persistentVolumeClaim:
        claimName: ${pvcName}
      subPath: ${subPath}
  params:
    ${paramStr}
"""
    writeFile file: "${runName}.yaml", text: taskYaml

    withCredentials([file(credentialsId: 'kubeconfig-jenkins', variable: 'KUBE_FILE')]) {
        script {
            try {
                sh "export KUBECONFIG=\$KUBE_FILE && kubectl apply -f ${runName}.yaml"
                echo "Started Tekton Task: ${runName}"

                echo "Waiting for Pod to initialize..."
                sh """
                    export KUBECONFIG=\$KUBE_FILE
                    until kubectl get pods -l tekton.dev/taskRun=${runName} --field-selector=status.phase!=Pending --no-headers 2>/dev/null | grep -q "${runName}"; do
                        sleep 1
                    done
                """

                echo 'Streaming Logs...'
                sh "export KUBECONFIG=\$KUBE_FILE && kubectl logs -l tekton.dev/taskRun=${runName} --all-containers --follow --max-log-requests=10"

                def status = ""
                int retry = 0
                while (retry < 5) {
                    status = sh(script: "export KUBECONFIG=\$KUBE_FILE && kubectl get taskrun ${runName} -o jsonpath='{.status.conditions[?(@.type==\"Succeeded\")].status}'", returnStdout: true).trim()
                    if (status == "True" || status == "False") break
                    sleep(2)
                    retry++
                }

                echo "[DEBUG] Task Final Status: '${status}'"

                if (status == 'True' && artifactsToFetch.size() > 0) {
                    echo "📦 Task Succeeded. Spawning Helper Pod to fetch artifacts..."

                    def helperYaml = """
apiVersion: v1
kind: Pod
metadata:
  name: ${helperPodName}
  labels:
    jenkins-build-id: "${buildId}"
    created-by: "jenkins-pipeline"
spec:
  terminationGracePeriodSeconds: 0
  containers:
  - name: helper
    image: alpine
    command: ["/bin/sh", "-c", "sleep 300"]
    volumeMounts:
    - name: data
      mountPath: /data
      subPath: ${subPath}
  volumes:
  - name: data
    persistentVolumeClaim:
      claimName: ${pvcName}
"""
                    writeFile file: "helper-${runName}.yaml", text: helperYaml

                    try {
                        sh "export KUBECONFIG=\$KUBE_FILE && kubectl apply -f helper-${runName}.yaml"
                        sh "export KUBECONFIG=\$KUBE_FILE && kubectl wait --for=condition=Ready pod/${helperPodName} --timeout=60s"

                        artifactsToFetch.each { filePath ->
                            def fileName = filePath.tokenize('/').last()
                            try {
                                sh "export KUBECONFIG=\$KUBE_FILE && kubectl cp ${helperPodName}:/data/${filePath} ./${fileName}"
                                echo "✅ Retrieved: ${fileName}"
                            } catch (Exception e) {
                                echo "⚠️ Warning: Could not fetch ${filePath}"
                            }
                        }
                    } finally {
                        sh "export KUBECONFIG=\$KUBE_FILE && kubectl delete pod ${helperPodName} --force --grace-period=0 --ignore-not-found"
                    }
                } else if (status != 'True') {
                    def msg = sh(script: "export KUBECONFIG=\$KUBE_FILE && kubectl get taskrun ${runName} -o jsonpath='{.status.conditions[0].message}'", returnStdout: true).trim()
                    error "❌ Tekton Task Failed! Status: ${status}, Message: ${msg}"
                }

            } catch (Exception e) {
                echo "Error running Tekton Task: ${e.message}"
                throw e
            }
        }
    }
}