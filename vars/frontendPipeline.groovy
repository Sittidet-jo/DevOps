// vars/frontendPipeline.groovy

def updateKustomize(Map args) {
    def config = args.config ?: [:]
    def dockerInfo = args.dockerInfo
    def deployRegistry = args.deployRegistry

    if (!dockerInfo?.imageTag) error('dockerInfo.imageTag is required for Kustomize update')

    def projectName = config.projectName
    def deployEnv   = (config.deployEnv ?: config.imageEnv)
    def imageToSet  = (deployRegistry == 'gitlab') ? dockerInfo.gitlabRegistryImage : dockerInfo.internalRegistryImage

    def manifestRepoUrl = "${config.gitlab?.baseUrl}/${config.gitlab?.manifestPath}"
    def gitlabImagePath = config.gitlab?.sourcePath

    def d = config.deployment ?: [:]
    def deployName     = d.deployName ?: "${projectName}-deployment"
    def serviceName    = d.serviceName ?: "${projectName}-service"
    def namespace      = d.namespace ?: 'default'
    def replicas       = d.replicas ?: 1
    def containerPort  = d.containerPort ?: 3000
    def targetPort     = d.targetPort ?: containerPort
    def nodePort       = d.nodePort
    def imagePullSecret = d.imagePullSecret
    def envType        = d.envType

    lock(resource: "${projectName}_manifest_repo") {
        kustomize.call([
            imageToSet: imageToSet,
            projectType: config.projectType,
            envType: envType,
            manifestRepoUrl: manifestRepoUrl,
            manifestBranch: "${projectName}-manifest",
            credentialsId: config.credentials?.gitlab ?: 'GITLAB_CREDENTIALS',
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
            rollout           : config.rollout,
            smoke             : config.rollout?.smoke,
            historyLimit      : config.rollout?.historyLimit,
            scalingStrategy   : config.scalingStrategy, 
            keda              : config.keda,            
            ci                : config.ci,              
            hpa               : config.hpa,             
            vpa               : config.vpa,             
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
    def deployName     = d.deployName ?: "${projectName}-deployment"
    def serviceName    = d.serviceName ?: "${projectName}-service"
    def namespace      = d.namespace ?: 'default'
    def replicas       = (d.replicas ?: 3) as int
    def containerPort  = (d.containerPort ?: 3000) as int
    def targetPort     = (d.targetPort ?: containerPort) as int
    def nodePort       = d.nodePort
    def imagePullSecret = d.imagePullSecret
    def envType        = d.envType

    lock(resource: "${projectName}_manifest_repo") {
        kustomize.call([
            imageToSet        : imageToSet,
            projectType       : cfg.projectType,
            envType           : envType,
            manifestRepoUrl   : manifestRepoUrl,
            manifestBranch    : "${projectName}-manifest",
            credentialsId     : cfg.credentials?.gitlab ?: 'GITLAB_CREDENTIALS',
            projectName       : projectName,
            deployEnv         : deployEnv,
            imageTag          : dockerInfo.imageTag,
            deployRegistry    : deployRegistry,
            gitlabImagePath   : gitlabImagePath,
            deployName        : deployName,
            serviceName       : serviceName,
            namespace         : namespace,
            replicas          : replicas,
            containerPort     : containerPort,
            targetPort        : targetPort,
            nodePort          : nodePort,
            imagePullSecret   : imagePullSecret,
            rollout           : cfg.rollout,
            smoke             : cfg.rollout?.smoke,
            historyLimit      : cfg.rollout?.historyLimit,
            scalingStrategy   : cfg.scalingStrategy,
            keda              : cfg.keda,
            ci                : cfg.ci,
            hpa               : cfg.hpa,
            vpa               : cfg.vpa,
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

def updateBlueGreenKustomize(Map args = [:]) {
    def config = args.config ?: [:]
    def dockerInfo = args.dockerInfo
    def deployRegistry = args.deployRegistry

    if (!dockerInfo?.imageTag) error('dockerInfo.imageTag is required for Kustomize update')

    def projectName = config.projectName
    def deployEnv   = (config.deployEnv ?: config.imageEnv)
    def imageToSet  = (deployRegistry == 'gitlab') ? dockerInfo.gitlabRegistryImage : dockerInfo.internalRegistryImage

    def manifestRepoUrl = "${config.gitlab?.baseUrl}/${config.gitlab?.manifestPath}"
    def gitlabImagePath = config.gitlab?.sourcePath

    def d = config.deployment ?: [:]
    def deployName     = d.deployName ?: "${projectName}-deployment"
    def serviceName    = d.serviceName ?: "${projectName}-service"
    def namespace      = d.namespace ?: 'default'
    def replicas       = d.replicas ?: 1
    def containerPort  = d.containerPort ?: 3000
    def targetPort     = d.targetPort ?: containerPort
    def nodePort       = d.nodePort
    def imagePullSecret = d.imagePullSecret
    def envType        = d.envType

    lock(resource: "${projectName}_manifest_repo") {
        kustomize.call([
            imageToSet: imageToSet,
            projectType: config.projectType,
            envType: envType,
            manifestRepoUrl: manifestRepoUrl,
            manifestBranch: "${projectName}-manifest",
            credentialsId: config.credentials?.gitlab ?: 'GITLAB_CREDENTIALS',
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
            rollout           : config.rollout,
            smoke             : config.rollout?.smoke,
            historyLimit      : config.rollout?.historyLimit,
            scalingStrategy   : config.scalingStrategy,
            keda              : config.keda,
            ci                : config.ci,
            hpa               : config.hpa,
            vpa               : config.vpa,
            cpuRequest     : d.cpuRequest,
            cpuLimit       : d.cpuLimit,
            memRequest     : d.memRequest,
            memLimit       : d.memLimit,
            blueGreenEnabled: true,
            deployment        : d
        ])
    }
}