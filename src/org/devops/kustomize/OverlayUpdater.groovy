package org.devops.kustomize

class OverlayUpdater implements Serializable {

  def steps
  OverlayUpdater(steps=null) { this.steps = steps }

  void updateOverlay(Map config, boolean rolloutEnabled) {
    boolean enableKHC = ((config.kubeHealthCheck ?: config.ci?.kubeHealthCheck ?: 'No') == 'Yes')
    boolean isCanary  = rolloutEnabled || ((config.ci?.deployStrategy ?: 'standard') == 'canary' || (config.rollout?.enabled ?: false))
    boolean wantAnalysis = isCanary && ((config.analysis ?: config.ci?.analysis ?: 'No') == 'Yes')

    boolean useHpa = config.hpa?.enabled
    boolean useKeda = config.keda?.enabled

    def d = (config.deployment ?: [:])

    def containerPort = (d.containerPort ?: config.containerPort ?: 3000) as int
    def targetPort    = (d.targetPort    ?: config.targetPort    ?: containerPort) as int

    def projectType      = d.projectType      ?: config.projectType
    def envType          = d.envType          ?: config.envType
    def volumeSecretName = d.secretName       ?: config.volumeSecretName
    def configMapName    = d.configMapName    ?: config.configMapName

    def vm = (d.volumeMounts ?: []).find { it.name == 'config-volume' } ?: [:]
    def volumeMountPath = vm.mountPath ?: config.volumeMountPath
    def volumeSubPath   = vm.subPath   ?: config.volumeSubPath

    // resources
    def cpuReq  = d.cpuRequest ?: config.cpuRequest
    def memReq  = d.memRequest ?: config.memRequest
    def cpuLim  = d.cpuLimit   ?: config.cpuLimit
    def memLim  = d.memLimit   ?: config.memLimit

    Closure fixPort = { p ->
      if (!p) return containerPort
      def s = p.toString().trim()
      return (s == '{containerPort}') ? containerPort : s
    }

    def env = d.env ?: config.env
    def sProbe = d.startupProbe ?: config.startupProbe
    def rProbe = d.readinessProbe ?: config.readinessProbe
    def lProbe = d.livenessProbe  ?: config.livenessProbe

    if (!config.rollout && config.rolloutSpec) {
      config.rollout = config.rolloutSpec
    }

    steps.echo "[DEBUG] wantAnalysis=${wantAnalysis}, hasSmoke=${config.rollout?.smoke != null}, steps=${config.rollout?.steps}"
    steps.echo "FLAGS -> rolloutEnabled=${rolloutEnabled}, enableKHC=${enableKHC}, wantAnalysis=${wantAnalysis}"
    steps.echo "PORTS -> containerPort=${containerPort}, targetPort=${targetPort}"

    steps.dir("manifest-repo/overlays/${config.deployEnv}") {
      if (!steps.fileExists('kustomization.yaml')) {
        throw new RuntimeException("Kustomization file not found in overlays/${config.deployEnv}")
      }

      steps.timeout(time: 10, unit: 'SECONDS') {
        steps.waitUntil {
          return steps.fileExists('../../base/rollout.yaml') || steps.fileExists('../../base/deployment.yaml')
        }
      }

      if (useHpa || useKeda) {
          steps.echo "[INFO] AutoScaling (HPA/KEDA) Enabled: Removing static replicas from overlay"
          steps.sh '''
            if command -v yq >/dev/null 2>&1; then
               yq eval -i 'del(.replicas)' kustomization.yaml || true
            else
               sed -i '/^replicas:/,/^[^[:space:]]/d' kustomization.yaml || true
            fi
          '''
          steps.writeFile file: 'remove-replicas.yaml', text: '''
- op: remove
  path: /spec/replicas
'''
          steps.sh "kustomize edit add patch --path remove-replicas.yaml --kind Rollout"
      } else {
          if (rolloutEnabled) {
             steps.sh "yq eval -i 'del(.replicas)' kustomization.yaml || true"
          } else {
             steps.echo "Updating Kustomize overlay: set replicas ${config.replicas}"
             def setReplicaCmd = "kustomize edit set replicas ${config.deployName}=${config.replicas}"
             def rc = steps.sh(script: setReplicaCmd, returnStatus: true)
             if (rc != 0) {
                steps.echo "[WARN] '${setReplicaCmd}' failed; fallback edit file"
                steps.sh '''
                  if ! grep -q "^replicas:" kustomization.yaml; then
                    printf "\\nreplicas:\\n" >> kustomization.yaml
                  fi
                '''
                steps.sh """
                  grep -q "name: ${config.deployName}" kustomization.yaml || \
                  printf "  - name: ${config.deployName}\\n    count: ${config.replicas}\\n" >> kustomization.yaml
                """
             }
          }
      }

      // kustomize-native edits
      steps.echo "Updating Kustomize overlay: set image ${config.imageToSet}"
      steps.sh "kustomize edit set image ${config.kustomizeImagePlaceholder ?: config.projectName}=${config.imageToSet}"
      steps.sh "kustomize edit set namesuffix -- -${config.deployEnv}"
      steps.sh "kustomize edit set namespace ${config.namespace}"
      steps.sh "kustomize edit add config ../../base/kustomize-config.yaml"

      // Patch (workload / service / canary optional)
      def workloadKind = rolloutEnabled ? 'Rollout' : 'Deployment'
      def stableSvcName = "${config.serviceName}-stable"
      def canarySvcName = "${config.serviceName}-canary"
      def stableNodePort = config.nodePort
      def canaryNodePort = config.nodePort + 10

      def replicaPatch = ""
      if (!useHpa && !useKeda) {
          replicaPatch = """\
apiVersion: ${rolloutEnabled ? 'argoproj.io/v1alpha1' : 'apps/v1'}
kind: ${workloadKind}
metadata:
  name: ${config.deployName}
spec:
  replicas: ${config.replicas}
"""
      } else {
          replicaPatch = ""
          steps.echo "[DEBUG] projectType=${projectType}, envType=${envType}, " +
              "volumeSecretName=${volumeSecretName}, volumeMountPath=${volumeMountPath}, volumeSubPath=${volumeSubPath}"
      }

      String containerExtras = ''
      String volumeBlock = ''
      if (projectType == 'backend' &&
          envType == 'config.yaml' &&
          volumeSecretName && volumeMountPath && volumeSubPath) {

        containerExtras = """
          volumeMounts:
            - name: config-volume
              mountPath: ${volumeMountPath}
              subPath: ${volumeSubPath}"""

        volumeBlock = """
      volumes:
        - name: config-volume
          secret:
            secretName: ${volumeSecretName}"""

      } else if (projectType == 'backend' && (envType == '.env' || envType == 'configMap')) {
        def envSources = []

        if (configMapName) {
            if (envType == 'configMap') {
                 envSources << """
            - configMapRef:
                name: ${configMapName}"""
            } else {
                envSources << """
            - secretRef:
                name: ${configMapName}"""
            }
        }

        def extras = config.deployment?.extraEnvFrom ?: []
        extras.each { item ->
            if (item.configMapRef) {
                envSources << """
            - configMapRef:
                name: ${item.configMapRef}"""
            }
            if (item.secretRef) {
                envSources << """
            - secretRef:
                name: ${item.secretRef}"""
            }
        }

        if (!envSources.isEmpty()) {
            containerExtras = """
          envFrom:${envSources.join('')}"""
        }
      }

      def mergedConfig = config.clone()

      if (config.rolloutSpec && !mergedConfig.rolloutSpec) {
        mergedConfig.rolloutSpec = config.rolloutSpec.clone()
      }
      if (config.rollout && !mergedConfig.rollout) {
        mergedConfig.rollout = config.rollout.clone()
      }
      if (!mergedConfig.rollout) {
        mergedConfig.rollout = [:]
      }

      if (!mergedConfig.rollout.containsKey('smoke') && (config.rollout?.smoke || config.smoke)) {
        mergedConfig.rollout.smoke = (config.rollout?.smoke ?: config.smoke)
      }

      steps.echo "[DEBUG][RolloutHelper] merged rollout keys -> ${mergedConfig.rollout?.keySet()}"
      steps.echo "[DEBUG][RolloutHelper] rollout.smoke? ${mergedConfig.rollout?.smoke != null}, stepsSpec? ${mergedConfig.rolloutSpec?.strategy?.canary?.steps != null}, stepsTop? ${mergedConfig.rollout?.steps != null}"

      String canaryPatch = ''
      if (rolloutEnabled) {
        String svcBase = (config.serviceName ?: '').toString()
        String envName = (config.deployEnv  ?: '').toString()

        String stableSvcFinal = "${svcBase}-stable-${envName}"
        String canarySvcFinal = "${svcBase}-canary-${envName}"

        mergedConfig.rollout = (mergedConfig.rollout ?: [:])
        mergedConfig.rollout.serviceRefs = [
          stableService: stableSvcFinal,
          canaryService: canarySvcFinal
        ]

        // ให้ smoke วิ่งไปที่ canary svc ที่ชื่อถูกต้อง
        mergedConfig.rollout.smoke = (mergedConfig.rollout.smoke ?: [:])
        String svcPortStr = String.valueOf(targetPort ?: containerPort)
        mergedConfig.rollout.smoke.baseUrl = 'http://' + canarySvcFinal + ':' + svcPortStr

        canaryPatch = wantAnalysis ? RolloutHelper.canaryPatch(mergedConfig)
                                  : RolloutHelper.canaryStepsOnly(mergedConfig)
      }

      String resourceBlock = ''
      if (cpuReq || memReq || cpuLim || memLim) {
        resourceBlock = """
          resources:
            requests:${(cpuReq || memReq) ? '' : ' {}'}
              ${cpuReq ? "cpu: ${cpuReq}" : ''}
              ${memReq ? "memory: ${memReq}" : ''}
            limits:${(cpuLim || memLim) ? '' : ' {}'}
              ${cpuLim ? "cpu: ${cpuLim}" : ''}
              ${memLim ? "memory: ${memLim}" : ''}"""
      }

      String startupProbeBlock = ''
      if (enableKHC && sProbe) {
        startupProbeBlock = """
          startupProbe:
            httpGet:
              path: ${rProbe.path}
              port: ${fixPort(rProbe.port)}
            failureThreshold: ${rProbe.failureThreshold ?: 30}
            periodSeconds: ${rProbe.periodSeconds ?: 10}
            timeoutSeconds: ${rProbe.timeoutSeconds ?: 5}"""
      }

      String envBlock = ''
      if (env && env instanceof Map) {
        envBlock = "          env:\n"
        env.each { k, v ->
           envBlock += "            - name: ${k}\n"
           envBlock += "              value: \"${v}\"\n"
        }
      }

      String readinessProbeBlock = ''
      if (enableKHC && rProbe) {
        readinessProbeBlock = """
          readinessProbe:
            httpGet:
              path: ${rProbe.path}
              port: ${fixPort(rProbe.port)}
            initialDelaySeconds: ${rProbe.initialDelaySeconds ?: 5}
            periodSeconds: ${rProbe.periodSeconds ?: 5}
            timeoutSeconds: ${sProbe.timeoutSeconds ?: 5}"""
      }

      String livenessProbeBlock = ''
      if (enableKHC && lProbe) {
        livenessProbeBlock = """
          livenessProbe:
            httpGet:
              path: ${lProbe.path}
              port: ${fixPort(lProbe.port)}
            initialDelaySeconds: ${lProbe.initialDelaySeconds ?: 15}
            periodSeconds: ${lProbe.periodSeconds ?: 10}
            timeoutSeconds: ${rProbe.timeoutSeconds ?: 5}"""
      }

        steps.writeFile file: 'patch-overrides.yaml', text: """\
apiVersion: ${rolloutEnabled ? 'argoproj.io/v1alpha1' : 'apps/v1'}
kind: ${workloadKind}
metadata:
  name: ${config.deployName}
spec:
  template:
    spec:
      imagePullSecrets:
        - name: ${config.imagePullSecret}
      containers:
        - name: ${config.projectName}
          image: ${config.imageToSet}
${envBlock}
          ports:
            - containerPort: ${containerPort}${containerExtras}
${resourceBlock}
${startupProbeBlock}
${readinessProbeBlock}
${livenessProbeBlock}
${volumeBlock}
${replicaPatch ? "---\n" + replicaPatch : ""}
---
apiVersion: v1
kind: Service
metadata:
  name: ${stableSvcName}
spec:
  \$patch: replace
  type: NodePort
  selector:
    app: ${config.projectName}
  ports:
    - name: ${config.portName ?: 'http'}
      protocol: TCP
      port: ${containerPort}
      targetPort: ${targetPort}
      nodePort: ${stableNodePort}
---
apiVersion: v1
kind: Service
metadata:
  name: ${canarySvcName}
spec:
  \$patch: replace
  type: NodePort
  selector:
    app: ${config.projectName}
  ports:
    - name: ${config.portName ?: 'http'}
      protocol: TCP
      port: ${containerPort}
      targetPort: ${targetPort}
      nodePort: ${canaryNodePort}

${canaryPatch}
"""

      // include patch to kustomization
      steps.sh '''
        set -e
        command -v yq >/dev/null 2>&1 || { echo "[FATAL] yq not found; please install yq"; exit 1; }
        yq eval -i '.patches = (.patches // [])' kustomization.yaml
        yq eval -i '.patches |= map(select(.path != "patch-overrides.yaml"))' kustomization.yaml
        yq eval -i '.patches += [{"path":"patch-overrides.yaml"}]' kustomization.yaml
        yq eval -i 'del(.patchesStrategicMerge)' kustomization.yaml
      '''

      // Blue/Green preview (optional)
      if (config.blueGreenEnabled in [true, 'true', 'True', 'YES', 'Yes']) {
        steps.echo '[INFO] Blue-Green mode enabled'
        def activeColor = steps.sh(
          script: "kubectl get svc ${config.serviceName} -n ${config.namespace} -o jsonpath='{.spec.selector.color}' 2>/dev/null || echo 'blue'",
          returnStdout: true
        ).trim()
        def nextColor = (activeColor == 'blue') ? 'green' : 'blue'
        def previewService = "${config.serviceName}-${nextColor}"
        def previewPort = (config.nodePort as int) + 10

        steps.sh """
          yq eval '.spec.template.metadata.labels.color = "${nextColor}"' -i patch-overrides.yaml
        """

        steps.writeFile file: "svc-preview-${nextColor}.yaml", text: """\
apiVersion: v1
kind: Service
metadata:
  name: ${previewService}
  namespace: ${config.namespace}
spec:
  type: NodePort
  selector:
    app: ${config.projectName}
    color: ${nextColor}
  ports:
    - port: ${config.containerPort}
      targetPort: ${config.targetPort}
      nodePort: ${previewPort}
"""
        steps.sh """
          grep -q 'svc-preview-${nextColor}.yaml' kustomization.yaml || \
          echo '\\nresources:\\n  - svc-preview-${nextColor}.yaml' >> kustomization.yaml
        """
        steps.echo "Preview to ${previewService} (NodePort ${previewPort})"
      }

      steps.echo "[INFO] Adding kustomize-config reference to Overlay"
      steps.sh "kustomize edit add config ../../base/kustomize-config.yaml"

      if (useKeda) {
          def targetNameWithSuffix = "${config.deployName}-${config.deployEnv}"
          
          steps.writeFile file: 'patch-scaledobject-ref.yaml', text: """
apiVersion: keda.sh/v1alpha1
kind: ScaledObject
metadata:
  name: ${config.deployName}-scaler
spec:
  scaleTargetRef:
    apiVersion: argoproj.io/v1alpha1
    kind: Rollout
    name: ${targetNameWithSuffix}
"""
          steps.sh "kustomize edit add patch --path patch-scaledobject-ref.yaml"
      }

      // Commit overlay
      steps.sh """
        set -e
        
        git config user.name "Jenkins CI Bot"
        git config user.email "ci-bot@example.com"

        git add .
        if ! git diff --cached --quiet; then
          git commit -m "[Jenkins] Update ${config.deployEnv} overlay for ${config.projectName} -> ${config.imageTag}"
          
          MAX_RETRIES=10
          count=0
          success=false
          
          echo "[Git] Commit created. Starting Push with Retry loop..."

          while [ \$count -lt \$MAX_RETRIES ]; do
            if git pull origin ${config.manifestBranch} --rebase; then
                echo "[Git] Pull rebase successful."
            else
                echo "[Git] Pull rebase failed (conflict?), retrying..."
                sleep 2
                count=\$((count + 1))
                continue
            fi

            if git push origin ${config.manifestBranch}; then
              echo "[Git] Push successful!"
              success=true
              break
            fi

            echo "[Git] Push failed (race condition?), retrying in 3s..."
            sleep 3
            count=\$((count + 1))
          done

          if [ "\$success" = "false" ]; then
             echo "[Git] Failed to push after \$MAX_RETRIES attempts."
             exit 1
          fi

        else
          echo "[INFO] No overlay changes."
        fi
      """

      // Sanity render
      steps.sh """#!/usr/bin/env bash
        set -Eeuo pipefail
        echo '[Sanity] kustomize build and verify image replacement'
        kustomize build . | tee /tmp/rendered.yaml >/dev/null
        if grep -q 'PLACEHOLDER_TAG' /tmp/rendered.yaml; then
          echo '[FATAL] image placeholder still present'
          exit 1
        fi
        if ! grep -q '${config.imageToSet.replaceAll('/', '\\\\/')}' /tmp/rendered.yaml; then
          echo '[FATAL] rendered manifests do not contain expected image: ${config.imageToSet}'
          grep -n 'image:' /tmp/rendered.yaml || true
          exit 1
        fi

        echo "--- end analysis ---"
      """
    }
  }

}
