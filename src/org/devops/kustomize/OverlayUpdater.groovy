package org.devops.kustomize

class OverlayUpdater implements Serializable {

  def steps
  OverlayUpdater(steps=null) { this.steps = steps }

  void updateOverlay(Map config, boolean rolloutEnabled) {
    def u = new Utils(this.steps)
    boolean enableKHC = ((config.kubeHealthCheck ?: config.ci?.kubeHealthCheck ?: 'No') == 'Yes')
    boolean isCanary  = rolloutEnabled || ((config.ci?.deployStrategy ?: 'standard') == 'canary' || (config.rollout?.enabled ?: false))
    boolean wantAnalysis = isCanary && ((config.analysis ?: config.ci?.analysis ?: 'No').toString().equalsIgnoreCase('Yes'))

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

    String smokeTestContent = ''
    String testFilePath = config.rollout?.smoke?.testFilePath ?: 'tests/smoke-test.json'
    
    if (steps.fileExists(testFilePath)) {
        smokeTestContent = steps.readFile(file: testFilePath)
        steps.echo "[INFO] Found smoke test collection at: ${testFilePath}"
    } else if (wantAnalysis) {
        steps.echo "[WARN] wantAnalysis is true but smoke test file NOT found at: ${testFilePath}"
    }

    steps.dir("manifest-repo/overlays/${config.deployEnv}") {
      if (!steps.fileExists('kustomization.yaml')) {
        throw new RuntimeException("Kustomization file not found in overlays/${config.deployEnv}")
      }

      // ── Cleanup ──────────────────────────────────────────────────────
      // ลบไฟล์เก่าทิ้งให้หมดเพื่อความสะอาด
      steps.sh "rm -f patch-*.yaml remove-replicas.yaml smoke-test-configmap.yaml smoke-test.json || true"
      steps.sh "yq eval -i 'del(.patches)' kustomization.yaml || true"
      steps.sh "yq eval -i 'del(.patchesStrategicMerge)' kustomization.yaml || true"
      steps.sh "yq eval -i 'del(.configurations)' kustomization.yaml || true"
      steps.sh "yq eval -i 'del(.resources[] | select(. == \"smoke-test-configmap.yaml\"))' kustomization.yaml || true"

      steps.timeout(time: 10, unit: 'SECONDS') {
        steps.waitUntil {
          return steps.fileExists('../../base/rollout.yaml') || steps.fileExists('../../base/deployment.yaml')
        }
      }

      if (smokeTestContent) {
          def cmName = "${config.projectName}-smoke-test-config"

          def indentedJson = smokeTestContent.split('\n').collect { "    " + it }.join('\n')

          steps.writeFile file: 'smoke-test-configmap.yaml', text: """\
apiVersion: v1
kind: ConfigMap
metadata:
  name: ${cmName}
data:
  smoke-test.json: |
${indentedJson}
"""
          steps.sh "kustomize edit add resource smoke-test-configmap.yaml || true"
      }

      if (useHpa || useKeda) {
          steps.echo "[INFO] AutoScaling (HPA/KEDA) Enabled: Removing static replicas from overlay"
          steps.sh "yq eval -i 'del(.replicas)' kustomization.yaml || true"
          steps.writeFile file: 'remove-replicas.yaml', text: '''
- op: remove
  path: /spec/replicas
'''
          steps.sh "kustomize edit add patch --path remove-replicas.yaml --kind Rollout || true"
      } else {
          if (rolloutEnabled) {
             steps.sh "yq eval -i 'del(.replicas)' kustomization.yaml || true"
          } else {
             steps.echo "Updating Kustomize overlay: set replicas ${config.replicas}"
             steps.sh "kustomize edit set replicas ${config.deployName}=${config.replicas ?: 1} || true"
          }
      }

      // kustomize-native edits
      steps.echo "Updating Kustomize overlay: set image ${config.projectName}=${config.imageToSet}"
      steps.sh "kustomize edit set image ${config.projectName}=${config.imageToSet}"
      steps.sh "kustomize edit set namesuffix -- -${config.deployEnv}"
      def targetNs = config.namespace ?: config.deployEnv ?: 'default'
      steps.sh "kustomize edit set namespace ${targetNs}"

      // Patch (workload / service / canary optional)
      def workloadKind = rolloutEnabled ? 'Rollout' : 'Deployment'

      def stableSvcName = "${config.serviceName}-stable"
      def canarySvcName = "${config.serviceName}-canary"
      
      def replicaPatch = ""
      if (!useHpa && !useKeda) {
          replicaPatch = """\
apiVersion: ${rolloutEnabled ? 'argoproj.io/v1alpha1' : 'apps/v1'}
kind: ${workloadKind}
metadata:
  name: ${config.deployName}
spec:
  replicas: ${config.replicas ?: 1}
"""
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

      boolean usePvc = d.logPvc?.enabled == true
      if (usePvc) {
          def pvcName = "${config.projectName}-logs-pvc"
          def mounts  = d.logPvc?.mounts

          if (!mounts) {
              def singlePath = d.logPvc?.mountPath ?: '/app/logs'
              mounts = [[ mountPath: singlePath ]]
          }

          String newMounts = ''
          mounts.each { m ->
          newMounts += """
            - name: logs-storage
              mountPath: ${m.mountPath}"""
          if (m.subPath) {
            newMounts += """
              subPath: ${m.subPath}"""
              }
          }

          if (containerExtras.contains('volumeMounts:')) {
              containerExtras = containerExtras.stripTrailing() + newMounts
          } else {
              containerExtras += """
                volumeMounts:${newMounts}"""
          }

      String newVolume = """
        - name: logs-storage
          persistentVolumeClaim:
            claimName: ${pvcName}-${config.deployEnv}"""

          if (volumeBlock.contains('volumes:')) {
              volumeBlock = volumeBlock.stripTrailing() + newVolume
          } else {
              volumeBlock += """
            volumes:${newVolume}"""
          }
      }

      def mergedConfig = config.clone()

      String canaryPatch = ''
      if (rolloutEnabled) {
        mergedConfig.rollout = (mergedConfig.rollout ?: [:])
        mergedConfig.rollout.serviceRefs = [
          stableService: stableSvcName,
          canaryService: canarySvcName
        ]

        def finalCanarySvc = "${canarySvcName}-${config.deployEnv}"

        if (mergedConfig.rollout.smoke) {
            String svcPortStr = String.valueOf(targetPort ?: containerPort)
            mergedConfig.rollout.smoke.baseUrl = 'http://' + finalCanarySvc + ':' + svcPortStr
        }

        canaryPatch = RolloutHelper.canaryPatch(mergedConfig)
      }

      String resourceBlock = ''
      if (cpuReq || memReq || cpuLim || memLim) {
        resourceBlock = """
          resources:
            requests:
              ${cpuReq ? "cpu: ${cpuReq}" : 'cpu: 100m'}
              ${memReq ? "memory: ${memReq}" : 'memory: 256Mi'}
            limits:
              ${cpuLim ? "cpu: ${cpuLim}" : 'cpu: 500m'}
              ${memLim ? "memory: ${memLim}" : 'memory: 512Mi'}"""
      }

      String startupProbeBlock = ''
      if (enableKHC && sProbe) {
        startupProbeBlock = """
          startupProbe:
            httpGet:
              path: ${sProbe.path ?: '/'}
              port: ${fixPort(sProbe.port)}
            failureThreshold: ${sProbe.failureThreshold ?: 30}
            periodSeconds: ${sProbe.periodSeconds ?: 10}
            timeoutSeconds: ${sProbe.timeoutSeconds ?: 5}"""
      }

      String envBlock = ''
      if (env && env instanceof Map && !env.isEmpty()) {
        envBlock = "          env:\n"
        env.each { k, v ->
           envBlock += "            - name: ${k}\n"
           envBlock += "              value: \"${v.toString().replace('"', '\\"')}\"\n"
        }
      }

      String readinessProbeBlock = ''
      if (enableKHC && rProbe) {
        readinessProbeBlock = """
          readinessProbe:
            httpGet:
              path: ${rProbe.path ?: '/'}
              port: ${fixPort(rProbe.port)}
            initialDelaySeconds: ${rProbe.initialDelaySeconds ?: 5}
            periodSeconds: ${rProbe.periodSeconds ?: 5}
            timeoutSeconds: ${rProbe.timeoutSeconds ?: 5}"""
      }

      String livenessProbeBlock = ''
      if (enableKHC && lProbe) {
        livenessProbeBlock = """
          livenessProbe:
            httpGet:
              path: ${lProbe.path ?: '/'}
              port: ${fixPort(lProbe.port)}
            initialDelaySeconds: ${lProbe.initialDelaySeconds ?: 15}
            periodSeconds: ${lProbe.periodSeconds ?: 10}
            timeoutSeconds: ${lProbe.timeoutSeconds ?: 5}"""
      }

      def pNameRaw = config.portName ?: 'http'
      def pName = (pNameRaw instanceof Map) ? 'http' : pNameRaw.toString()

      def stableNodePort = (config.nodePort && config.nodePort.toString().isInteger()) ? config.nodePort.toInteger() : 0
      def canaryNodePort = (stableNodePort > 0) ? (stableNodePort + 100) : 0
      def stableNodePortBlock = stableNodePort > 0 ? "nodePort: ${stableNodePort}" : ""
      def canaryNodePortBlock = canaryNodePort > 0 ? "nodePort: ${canaryNodePort}" : ""

      String servicePatch = ""
      if (rolloutEnabled) {
          servicePatch = """\
---
apiVersion: v1
kind: Service
metadata:
  name: ${stableSvcName}
spec:
  ports:
    - name: ${pName}
      port: ${containerPort}
      targetPort: ${targetPort}
${stableNodePortBlock ? '      ' + stableNodePortBlock : ''}
---
apiVersion: v1
kind: Service
metadata:
  name: ${canarySvcName}
spec:
  ports:
    - name: ${pName}
      port: ${containerPort}
      targetPort: ${targetPort}
${canaryNodePortBlock ? '      ' + canaryNodePortBlock : ''}
"""
      } else {
          servicePatch = """\
---
apiVersion: v1
kind: Service
metadata:
  name: ${config.serviceName}
spec:
  ports:
    - name: ${pName}
      port: ${containerPort}
      targetPort: ${targetPort}
${stableNodePortBlock ? '      ' + stableNodePortBlock : ''}
"""
      }

      String cronPatch = ""
      boolean useCron = ((config.deployCronJobs ?: config.ci?.deployCronJobs ?: 'Yes') == 'Yes') && (config.cronjobs instanceof List)
      
      if (useCron) {
          // เพิ่ม Indent (Space 4 เคาะ) ให้กับ Block ต่างๆ เพื่อให้โครงสร้างตรงกับ CronJob
          String cronEnvBlock = envBlock ? envBlock.replaceAll('(?m)^(?=.)', '    ') : ''
          String cronContainerExtras = containerExtras ? containerExtras.replaceAll('(?m)^(?=.)', '    ') : ''
          String cronResourceBlock = resourceBlock ? resourceBlock.replaceAll('(?m)^(?=.)', '    ') : ''
          String cronVolumeBlock = volumeBlock ? volumeBlock.replaceAll('(?m)^(?=.)', '    ') : ''

          config.cronjobs.each { cronJob ->
              def cronName = cronJob.name.toString()
              def cronBaseName = cronName.startsWith(config.projectName.toString())
                  ? cronName
                  : "${config.projectName}-${cronName}"

              cronPatch += """\
---
apiVersion: batch/v1
kind: CronJob
metadata:
  name: ${cronBaseName}
spec:
  jobTemplate:
    spec:
      template:
        spec:
          containers:
            - name: ${cronBaseName}
              image: ${config.imageToSet}
${cronEnvBlock}${cronContainerExtras}${cronResourceBlock}
${cronVolumeBlock}
"""
          }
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
        - name: ${config.imagePullSecret ?: 'imagePullSecretName'}
      containers:
        - name: ${config.projectName}
          image: ${config.imageToSet}
${envBlock}
          ports:
            - name: ${pName}
              containerPort: ${containerPort}
${containerExtras}
${resourceBlock}
${startupProbeBlock}
${readinessProbeBlock}
${livenessProbeBlock}
${volumeBlock}
${replicaPatch ? "---\n" + replicaPatch : ""}
${servicePatch}
${canaryPatch}
${cronPatch}
"""

      // Debug: Show the generated patch
      steps.sh "echo '--- DEBUG: patch-overrides.yaml content ---'; cat patch-overrides.yaml"

      // include patch to kustomization
      steps.sh '''
        set -e
        yq eval -i '.patches = (.patches // [])' kustomization.yaml
        yq eval -i '.patches |= map(select(.path != "patch-overrides.yaml"))' kustomization.yaml
        yq eval -i '.patches += [{"path":"patch-overrides.yaml"}]' kustomization.yaml
        yq eval -i 'del(.patchesStrategicMerge)' kustomization.yaml
      '''

      if (useKeda) {
          def targetNameWithSuffix = "${config.deployName}-${config.deployEnv}"
          steps.writeFile file: 'patch-scaledobject-ref.yaml', text: """
apiVersion: keda.sh/v1alpha1
kind: ScaledObject
metadata:
  name: ${config.deployName}-scaler
spec:
  scaleTargetRef:
    apiVersion: ${rolloutEnabled ? 'argoproj.io/v1alpha1' : 'apps/v1'}
    kind: ${workloadKind}
    name: ${targetNameWithSuffix}
"""
          steps.sh "kustomize edit add patch --path patch-scaledobject-ref.yaml || true"
      }

      steps.sh "git add . || true"
      steps.sh "git status"

      // Commit overlay
      u.gitCommitAndPush((config.manifestBranch ?: 'main').toString(), "[Jenkins] Update ${config.deployEnv} overlay for ${config.projectName} -> ${config.imageTag}".toString())

      // Sanity render
      steps.sh "kustomize build . > rendered.yaml"
    }
  }

}
