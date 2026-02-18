// vars/backendPipeline.groovy

def updateKustomize(Map args) {
  def cfg = args.config ?: [:]
  def dockerInfo     = args.dockerInfo
  def deployRegistry = args.deployRegistry
  if (!dockerInfo?.imageTag) error('dockerInfo.imageTag is required for Kustomize update')

  def projectName = cfg.projectName
  def deployEnv   = (cfg.deployEnv ?: cfg.imageEnv)
  def imageToSet  = (deployRegistry == 'gitlab') ? dockerInfo.gitlabRegistryImage : dockerInfo.internalRegistryImage

  def manifestRepoUrl = "${cfg.gitlab?.baseUrl}/${cfg.gitlab?.manifestPath}"
  def gitlabImagePath = cfg.gitlab?.sourcePath

  def d = cfg.deployment ?: [:]
  def deployName       = d.deployName ?: "${projectName}-deployment"
  def serviceName      = d.serviceName ?: "${projectName}-service"
  def namespace        = d.namespace ?: 'default'
  def replicas         = (d.replicas ?: 1) as int
  def containerPort    = (d.containerPort ?: 3000) as int
  def targetPort       = (d.targetPort ?: containerPort) as int
  def nodePort         = d.nodePort
  def imagePullSecret  = d.imagePullSecret

  def envType          = d.envType ?: 'configMap'
  def configMapName    = d.configMapName ?: 'backend-config'
  def secretName       = d.secretName ?: 'backend-secret'
  def volumeMounts     = d.volumeMounts ?: []
  def extraEnvFrom     = d.extraEnvFrom ?: []
  def serviceType      = d.serviceType ?: (nodePort ? 'NodePort' : 'ClusterIP')

  lock(resource: "${projectName}_manifest_repo") {
    kustomize.call([
      imageToSet: imageToSet,
      projectType: cfg.projectType,
      envType: envType,
      manifestRepoUrl: manifestRepoUrl,
      manifestBranch: "${projectName}-manifest",
      credentialsId: cfg.credentials?.gitlab ?: 'GITLAB_CREDENTIALS',
      projectName: projectName,
      deployEnv: deployEnv,
      imageTag: dockerInfo.imageTag,
      deployRegistry: deployRegistry,
      gitlabImagePath: gitlabImagePath,
      deployName: deployName,
      serviceName: serviceName,
      namespace: namespace,
      replicas: replicas,
      containerPort: containerPort,
      targetPort: targetPort,
      nodePort: nodePort,
      imagePullSecret: imagePullSecret,
      rollout           : cfg.rollout,
      smoke             : cfg.rollout?.smoke,
      historyLimit      : cfg.rollout?.historyLimit,
      scalingStrategy   : cfg.scalingStrategy,
      keda              : cfg.keda,
      ci                : cfg.ci,
      hpa               : cfg.hpa,
      vpa               : cfg.vpa,
      serviceType: serviceType,
      configMapName: configMapName,
      secretName: secretName,
      volumeMounts: volumeMounts,
      extraEnvFrom: extraEnvFrom,
      cpuRequest     : d.cpuRequest,
      cpuLimit       : d.cpuLimit,
      memRequest     : d.memRequest,
      memLimit       : d.memLimit,
      deployment        : d
    ])
  }
}

def updateCanaryKustomize(Map args = [:]) {
  def cfg = args.config ?: args
  def dockerInfo = args.dockerInfo ?: [:]
  def deployRegistry = args.deployRegistry
  if (!dockerInfo?.imageTag) error('dockerInfo.imageTag is required for Rollout Canary update')

  def projectName   = cfg.projectName
  def deployEnv     = (cfg.deployEnv ?: cfg.imageEnv)
  def imageToSet    = (deployRegistry == 'gitlab') ? dockerInfo.gitlabRegistryImage : dockerInfo.internalRegistryImage

  def manifestRepoUrl = "${cfg.gitlab?.baseUrl}/${cfg.gitlab?.manifestPath}"
  def gitlabImagePath = cfg.gitlab?.sourcePath

  def d = cfg.deployment ?: [:]
  def deployName       = d.deployName ?: "${projectName}-deployment"
  def serviceName      = d.serviceName ?: "${projectName}-service"
  def namespace        = d.namespace ?: 'default'
  def replicas         = (d.replicas ?: 2) as int
  def containerPort    = (d.containerPort ?: 3000) as int
  def targetPort       = (d.targetPort ?: containerPort) as int
  def nodePort         = d.nodePort
  def imagePullSecret  = d.imagePullSecret

  def envType          = d.envType ?: 'configMap'
  def configMapName    = d.configMapName ?: 'backend-config'
  def secretName       = d.secretName ?: 'backend-secret'
  def volumeMounts     = d.volumeMounts ?: []
  def extraEnvFrom     = d.extraEnvFrom ?: []
  def serviceType      = d.serviceType ?: (nodePort ? 'NodePort' : 'ClusterIP')
  def resources        = d.resources ?: [
    requests: [cpu:'100m', memory:'128Mi'],
    limits:   [cpu:'500m', memory:'512Mi']
  ]
  def probes = d.probes ?: [
    liveness:  [path: '/healthz', port: containerPort, initialDelaySeconds: 15, periodSeconds: 10],
    readiness: [path: '/ready',   port: containerPort, initialDelaySeconds: 5,  periodSeconds: 5]
  ]

  lock(resource: "${projectName}_manifest_repo") {
    kustomize.call([
      imageToSet: imageToSet,
      projectType: cfg.projectType,
      envType: envType,
      manifestRepoUrl: manifestRepoUrl,
      manifestBranch: "${projectName}-manifest",
      credentialsId: cfg.credentials?.gitlab ?: 'GITLAB_CREDENTIALS',
      projectName: projectName,
      deployEnv: deployEnv,
      imageTag: dockerInfo.imageTag,
      deployRegistry: deployRegistry,
      gitlabImagePath: gitlabImagePath,
      deployName: deployName,
      serviceName: serviceName,
      namespace: namespace,
      replicas: replicas,
      containerPort: containerPort,
      targetPort: targetPort,
      nodePort: nodePort,
      imagePullSecret: imagePullSecret,
      rollout           : cfg.rollout,
      smoke             : cfg.rollout?.smoke,
      historyLimit      : cfg.rollout?.historyLimit,
      scalingStrategy   : cfg.scalingStrategy,
      keda              : cfg.keda,
      ci                : cfg.ci,
      hpa               : cfg.hpa,
      vpa               : cfg.vpa,
      serviceType: serviceType,
      configMapName: configMapName,
      secretName: secretName,
      volumeMounts: volumeMounts,
      extraEnvFrom: extraEnvFrom,
      resources: resources,
      probes: probes,
      rolloutEnabled : cfg.rolloutEnabled,
      rolloutSpec    : cfg.rolloutSpec,
      kubeHealthCheck: (cfg.kubeHealthCheck ?: cfg?.ci?.kubeHealthCheck),
      analysis       : (cfg.analysis ?: cfg?.ci?.analysis),
      cpuRequest     : d.cpuRequest,
      cpuLimit       : d.cpuLimit,
      memRequest     : d.memRequest,
      memLimit       : d.memLimit,
      readinessProbe : d.readinessProbe,
      livenessProbe  : d.livenessProbe,
      deployment        : d
    ])
  }
}

def updateBlueGreenKustomize(Map args = [:])  {
  def cfg = args.config ?: [:]
  def dockerInfo     = args.dockerInfo
  def deployRegistry = args.deployRegistry
  if (!dockerInfo?.imageTag) error('dockerInfo.imageTag is required for Kustomize update')

  def projectName = cfg.projectName
  def deployEnv   = (cfg.deployEnv ?: cfg.imageEnv)
  def imageToSet  = (deployRegistry == 'gitlab') ? dockerInfo.gitlabRegistryImage : dockerInfo.internalRegistryImage

  def manifestRepoUrl = "${cfg.gitlab?.baseUrl}/${cfg.gitlab?.manifestPath}"
  def gitlabImagePath = cfg.gitlab?.sourcePath

  def d = cfg.deployment ?: [:]
  def deployName       = d.deployName ?: "${projectName}-deployment"
  def serviceName      = d.serviceName ?: "${projectName}-service"
  def namespace        = d.namespace ?: 'default'
  def replicas         = (d.replicas ?: 1) as int
  def containerPort    = (d.containerPort ?: 3000) as int
  def targetPort       = (d.targetPort ?: containerPort) as int
  def nodePort         = d.nodePort
  def imagePullSecret  = d.imagePullSecret

  def envType          = d.envType ?: 'configMap'
  def configMapName    = d.configMapName ?: 'backend-config'
  def secretName       = d.secretName ?: 'backend-secret'
  def volumeMounts     = d.volumeMounts ?: []
  def extraEnvFrom     = d.extraEnvFrom ?: []
  def serviceType      = d.serviceType ?: (nodePort ? 'NodePort' : 'ClusterIP')

  lock(resource: "${projectName}_manifest_repo") {
    kustomize.call([
      imageToSet: imageToSet,
      projectType: cfg.projectType,
      envType: envType,
      manifestRepoUrl: manifestRepoUrl,
      manifestBranch: "${projectName}-manifest",
      credentialsId: cfg.credentials?.gitlab ?: 'GITLAB_CREDENTIALS',
      projectName: projectName,
      deployEnv: deployEnv,
      imageTag: dockerInfo.imageTag,
      deployRegistry: deployRegistry,
      gitlabImagePath: gitlabImagePath,
      deployName: deployName,
      serviceName: serviceName,
      namespace: namespace,
      replicas: replicas,
      containerPort: containerPort,
      targetPort: targetPort,
      nodePort: nodePort,
      imagePullSecret: imagePullSecret,
      rollout           : cfg.rollout,
      smoke             : cfg.rollout?.smoke,
      historyLimit      : cfg.rollout?.historyLimit,
      scalingStrategy   : cfg.scalingStrategy,
      keda              : cfg.keda,
      ci                : cfg.ci,
      hpa               : cfg.hpa,
      vpa               : cfg.vpa,
      serviceType: serviceType,
      configMapName: configMapName,
      secretName: secretName,
      volumeMounts: volumeMounts,
      extraEnvFrom: extraEnvFrom,
      cpuRequest     : d.cpuRequest,
      cpuLimit       : d.cpuLimit,
      memRequest     : d.memRequest,
      memLimit       : d.memLimit,
      blueGreenEnabled: true,
      deployment        : d
    ])
  }
}