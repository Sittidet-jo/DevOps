package org.devops.kustomize

class BaseGenerator implements Serializable {

  def steps
  BaseGenerator(steps=null) { this.steps = steps }

  void ensureBase(Map config, boolean rolloutEnabled) {
    def u = new Utils(this.steps)
    def stepsBlock = RolloutHelper.stepsBlock(config)
    
    boolean useHpa = config.hpa?.enabled
    boolean useVpa = config.vpa?.enabled
    boolean useKeda = config.keda?.enabled

    steps.dir('manifest-repo') {
      def resourceList = []
      
      if (rolloutEnabled) {
          resourceList.addAll([
            'rollout.yaml',
            'service-stable.yaml',
            'service-canary.yaml',
            'analysis-template-curl.yaml',
            'analysis-template-prometheus.yaml',
            'rbac-analysis-job.yaml'
          ])
      } else {
          resourceList.addAll([
            'deployment.yaml',
            'service.yaml'
          ])
      }

      if (useHpa) resourceList.add('hpa.yaml')
      if (useVpa) resourceList.add('vpa.yaml')
      if (useKeda) resourceList.add('scaledobject.yaml')

      def kustomizeConfigContent = """\
nameReference:
- kind: Service
  fieldSpecs:
  - path: spec/strategy/canary/stableService
    kind: Rollout
  - path: spec/strategy/canary/canaryService
    kind: Rollout
  - path: spec/strategy/blueGreen/activeService
    kind: Rollout
  - path: spec/strategy/blueGreen/previewService
    kind: Rollout
- kind: Rollout
  fieldSpecs:
  - path: spec/scaleTargetRef/name
    kind: ScaledObject
  - path: spec/scaleTargetRef/name
    kind: HorizontalPodAutoscaler
  - path: spec/targetRef/name
    kind: VerticalPodAutoscaler
- kind: Deployment
  fieldSpecs:
  - path: spec/scaleTargetRef/name
    kind: ScaledObject
  - path: spec/scaleTargetRef/name
    kind: HorizontalPodAutoscaler
  - path: spec/targetRef/name
    kind: VerticalPodAutoscaler
- kind: AnalysisTemplate
  fieldSpecs:
  - path: spec/strategy/canary/steps/analysis/templates/templateName
    kind: Rollout
  - path: spec/strategy/canary/steps[]/analysis/templates[]/templateName
    kind: Rollout
"""
      u.write('base/kustomize-config.yaml', kustomizeConfigContent)

      StringBuilder kb = new StringBuilder()
      kb.append("resources:\n")
      resourceList.each { res -> kb.append("  - ${res}\n") }
      kb.append("configurations:\n")
      kb.append("  - kustomize-config.yaml\n")

      u.write('base/kustomization.yaml', kb.toString())

      if (rolloutEnabled) {
        def stableSvc = "${config.serviceName}-stable"
        def canarySvc = "${config.serviceName}-canary"

        def rolloutYaml = u.tmpl('org/devops/kustomize/base/rollout.tmpl', [
          DEPLOY_NAME : config.deployName,
          NAMESPACE   : config.namespace,
          REPLICAS    : config.replicas,
          APP_NAME    : config.projectName,
          IMAGE_PULL  : config.imagePullSecret,
          CON_PORT    : config.containerPort,
          STEPS_BLOCK : stepsBlock,
          STABLE_SVC  : stableSvc,
          CANARY_SVC  : canarySvc
        ])
        u.write('base/rollout.yaml', rolloutYaml)
      } else {
        def deployYaml = u.tmpl('org/devops/kustomize/base/deployment.tmpl', [
          DEPLOY_NAME:  config.deployName,
          NAMESPACE:    config.namespace,
          APP_NAME:     config.projectName,
          IMAGE_PH:     "${config.projectName}:PLACEHOLDER_TAG",
          IMAGE_PULL:   config.imagePullSecret,
          CON_PORT:     config.containerPort
        ])
        u.write('base/deployment.yaml', deployYaml)
      }

      if (useHpa) {
          def targetApi  = rolloutEnabled ? 'argoproj.io/v1alpha1' : 'apps/v1'
          def targetKind = rolloutEnabled ? 'Rollout' : 'Deployment'
          
          def hpaYaml = u.tmpl('org/devops/kustomize/base/hpa.tmpl', [
            NAME        : "${config.deployName}-hpa",
            TARGET_NAME : config.deployName,
            TARGET_API  : targetApi,
            TARGET_KIND : targetKind,
            MIN_REPLICAS: config.hpa.minReplicas,
            MAX_REPLICAS: config.hpa.maxReplicas,
            CPU_PERCENT : config.hpa.cpuPercent,
            MEM_PERCENT : config.hpa.memPercent
          ])
          u.write('base/hpa.yaml', hpaYaml)
      }

      if (useVpa) {
          def targetApi  = rolloutEnabled ? 'argoproj.io/v1alpha1' : 'apps/v1'
          def targetKind = rolloutEnabled ? 'Rollout' : 'Deployment'
          
          def vpaYaml = u.tmpl('org/devops/kustomize/base/vpa.tmpl', [
            NAME        : "${config.deployName}-vpa",
            TARGET_NAME : config.deployName,
            TARGET_API  : targetApi,
            TARGET_KIND : targetKind,
            UPDATE_MODE : config.vpa.mode ?: 'Off'
          ])
          u.write('base/vpa.yaml', vpaYaml)
      }

      if (useKeda) {
          def targetApi  = rolloutEnabled ? 'argoproj.io/v1alpha1' : 'apps/v1'
          def targetKind = rolloutEnabled ? 'Rollout' : 'Deployment'

          StringBuilder sb = new StringBuilder()
          sb.append("apiVersion: keda.sh/v1alpha1\n")
          sb.append("kind: ScaledObject\n")
          sb.append("metadata:\n")
          sb.append("  name: ${config.deployName}-scaler\n")
          sb.append("spec:\n")
          sb.append("  scaleTargetRef:\n")
          sb.append("    apiVersion: ${targetApi}\n")
          sb.append("    kind: ${targetKind}\n")
          sb.append("    name: ${config.deployName}\n")
          sb.append("  minReplicaCount: ${config.keda.minReplicas}\n")
          sb.append("  maxReplicaCount: ${config.keda.maxReplicas}\n")
          sb.append("  pollingInterval: ${config.keda.pollingInterval ?: 30}\n")
          sb.append("  cooldownPeriod: ${config.keda.cooldownPeriod ?: 300}\n")

          if (config.keda.advanced) {
              sb.append("  advanced:\n")
              def adv = config.keda.advanced
              if (adv.horizontalPodAutoscalerConfig) {
                  sb.append("    horizontalPodAutoscalerConfig:\n")
                  def hpaCfg = adv.horizontalPodAutoscalerConfig
                  if (hpaCfg.behavior) {
                      sb.append("      behavior:\n")
                      def behav = hpaCfg.behavior

                      def writeBehaviorFunc = { type, settings ->
                          sb.append("        ${type}:\n")
                          if (settings.stabilizationWindowSeconds != null) {
                              sb.append("          stabilizationWindowSeconds: ${settings.stabilizationWindowSeconds}\n")
                          }
                          if (settings.policies) {
                              sb.append("          policies:\n")
                              settings.policies.each { p ->
                                  sb.append("          - type: ${p.type}\n")
                                  sb.append("            value: ${p.value}\n")
                                  sb.append("            periodSeconds: ${p.periodSeconds}\n")
                              }
                          }
                      }

                      if (behav.scaleUp) writeBehaviorFunc('scaleUp', behav.scaleUp)
                      if (behav.scaleDown) writeBehaviorFunc('scaleDown', behav.scaleDown)
                  }
              }
          }

          sb.append("  triggers:\n")
          config.keda.triggers.each { t ->
              sb.append("  - type: ${t.type}\n")
              def mType = t.metricType ?: (t.metadata ? t.metadata.metricType : null)

              if (mType) {
                  sb.append("    metricType: ${mType}\n")
              }

              sb.append("    metadata:\n")
              if (t.metadata) {
                  t.metadata.each { k, v ->
                      if (k != 'metricType') {
                          sb.append("      ${k}: '${v}'\n")
                      }
                  }
              }
          }

          u.write('base/scaledobject.yaml', sb.toString())
      }

      def analysisTemplateYaml = u.tmpl('org/devops/kustomize/base/analysis-template-curl.tmpl', [
        APP_NAME : config.projectName
      ])
      u.write('base/analysis-template-curl.yaml', analysisTemplateYaml)

      def promUrl =
        (config?.env instanceof Map ? config.env?.PROMETHEUS_HOST_URL : null) ?:
        (config?.PROMETHEUS_HOST_URL) ?:
        (steps?.env?.PROMETHEUS_HOST_URL) ?:
        (steps?.env?.PROM_URL)
 
        promUrl = promUrl?.toString()?.trim()

        if (!promUrl) {
          steps.error("PROMETHEUS_HOST_URL is required")
        }

      def analysisPromYaml = u.tmpl('org/devops/kustomize/base/analysis-template-prometheus.tmpl', [
        APP_NAME : config.projectName,
        NAMESPACE : config.namespace ?: 'default',
        PROM_URL : promUrl
      ])
      u.write('base/analysis-template-prometheus.yaml', analysisPromYaml)

      if (rolloutEnabled) {
        def stableName = "${config.serviceName}-stable"
        def canaryName = "${config.serviceName}-canary"
        def stableSvcYaml = u.tmpl('org/devops/kustomize/base/service-stable.tmpl', [
          SVC_NAME : stableName, CON_PORT : config.containerPort, TGT_PORT : config.targetPort, NODE_PORT: config.nodePort, APP_NAME : config.projectName
        ])
        u.write('base/service-stable.yaml', stableSvcYaml)
        def canarySvcYaml = u.tmpl('org/devops/kustomize/base/service-canary.tmpl', [
          SVC_NAME : canaryName, CON_PORT : config.containerPort, TGT_PORT : config.targetPort, APP_NAME : config.projectName
        ])
        u.write('base/service-canary.yaml', canarySvcYaml)
      } else {
        def svcYaml = u.tmpl('org/devops/kustomize/base/service.tmpl', [
          SVC_NAME: config.serviceName, CON_PORT: config.containerPort, TGT_PORT: config.targetPort, NODE_PORT: config.nodePort, APP_NAME: config.projectName
        ])
        u.write('base/service.yaml', svcYaml)
      }

      def rbacYaml = u.tmpl('org/devops/kustomize/base/rbac-analysis-job.tmpl', [
        APP_NAME : config.projectName, NAMESPACE: config.namespace ?: 'default'
      ])
      u.write('base/rbac-analysis-job.yaml', rbacYaml)

      ['test','dev', 'poc', 'uat', 'prd'].each { envName ->
        def p = "overlays/${envName}"
        steps.sh "mkdir -p ${p}"
        if (!steps.fileExists("${p}/kustomization.yaml")) {
          def ov = u.tmpl('org/devops/kustomize/overlays/kustomization.tmpl', [:])
          u.write("${p}/kustomization.yaml", ov)
        }
      }

      steps.sh """
        set -e

        git config user.name "Jenkins CI Bot"
        git config user.email "ci-bot@example.com"

        git add .
        
        if ! git diff --cached --quiet; then
          git commit -m "[Jenkins] Ensure base & overlays skeleton for ${config.projectName}"
          
          MAX_RETRIES=10
          count=0
          success=false
          
          echo "[Git] Commit created. Starting Push with Retry loop..."

          while [ \$count -lt \$MAX_RETRIES ]; do
            
            if git ls-remote --exit-code --heads origin ${config.manifestBranch}; then
                echo "[Git] Remote branch found. Pulling changes..."
                
                if git pull origin ${config.manifestBranch} --rebase; then
                    echo "[Git] Pull rebase successful."
                else
                    echo "[Git] Pull rebase failed (conflict?), retrying..."
                    sleep 2
                    count=\$((count + 1))
                    continue
                fi
            else
                echo "[Git] Remote branch not found (New Branch). Skipping pull."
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
          echo "[INFO] No base changes."
        fi
      """
    }
  }
}