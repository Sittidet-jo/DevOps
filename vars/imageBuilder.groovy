def call(Map config) {
    echo "Received config in docker.call: ${config}"

    config.projectName = config.projectName ?: error('projectName is required for docker.groovy')
    config.deployEnv   = config.deployEnv   ?: error('deployEnv is required for docker.groovy')

    config.customVersion = config.customVersion ?: ''
    config.forceRebuild  = config.forceRebuild ?: 'No'
    def nodeOptions    = (config.nodeOptions ?: '--max-old-space-size=3072').toString()
    def nextMaxWorkers = (config.nextMaxWorkers ?: '2').toString()
    def imageTag       = config.customVersion ? config.customVersion : "${env.BUILD_NUMBER}"
    def builderName    = (config.builderName ?: 'mybuilder').toString()

    def fr = config.forceRebuild
    boolean force = false
    if (fr instanceof Boolean) {
        force = fr
    } else if (fr != null) {
        force = fr.toString().trim().equalsIgnoreCase('yes') ||
                fr.toString().trim().equalsIgnoreCase('true') ||
                fr.toString().trim() == '1' ||
                fr.toString().trim().equalsIgnoreCase('y')
    }

    def contextDir      = (config.sourcesPath ?: '.')
    def gitlabHost      = (config.gitlabRegistryHost ?: env.GITLAB_REGISTRY_HOST ?: error("[Docker] gitlabRegistryHost is required — set config.gitlab.registryHost"))
    def gitlabImagePath = (env.GITLAB_IMAGE_PATH ?: config.gitlabImagePath ?: (config.gitlab?.sourcePath) ?: "${config.projectName}")
    def gitlabImage     = "${gitlabHost}/${gitlabImagePath}/${config.deployEnv}:${imageTag}"
    def cacheImage      = "${gitlabHost}/${gitlabImagePath}/${config.deployEnv}:cache"
    def localTag        = "${config.projectName}-${config.deployEnv}:${imageTag}"

    def noCacheFlg   = force ? '--no-cache' : ''
    def cacheFromFlg = force ? '' : "--cache-from=type=registry,ref=${cacheImage}"
    def cacheToFlg   = "--cache-to=type=registry,ref=${cacheImage},mode=max"

    sh 'docker version'

    if (config.envFileCredentialId) {
        if (config.envCredType == 'text') {
            echo 'Using .env.production from secret text'
            withCredentials([string(credentialsId: config.envFileCredentialId, variable: 'ENV_CONTENT')]) {
                writeFile file: '.env.production', text: env.ENV_CONTENT
            }
        } else {
            echo 'Using .env.production from secret file'
            withCredentials([file(credentialsId: config.envFileCredentialId, variable: 'ENV_FILE')]) {
                sh "cp \$ENV_FILE .env.production"
            }
        }
    }

    echo "Logging in to GitLab Registry: ${gitlabHost}"
    withCredentials([usernamePassword(credentialsId: config.gitlabDeployTokenId, usernameVariable: 'GITLAB_USER', passwordVariable: 'GITLAB_PASSWORD')]) {
        sh "echo \"\$GITLAB_PASSWORD\" | docker login ${gitlabHost} -u \"\$GITLAB_USER\" --password-stdin"
    }

    if (config.customVersion) {
        def imageExists = sh(
            script: "docker manifest inspect ${gitlabImage} > /dev/null 2>&1",
            returnStatus: true
        ) == 0

        if (imageExists) {
            def latestTag = sh(
                script: 'git describe --tags --abbrev=0 2>/dev/null || true',
                returnStdout: true
            ).trim().replaceFirst(/^v/, '')

            def suggestion
            if (latestTag && latestTag ==~ /^\d+\.\d+\.\d+$/) {
                def parts = latestTag.tokenize('.')
                def nextPatch = "${parts[0]}.${parts[1]}.${(parts[2] as int) + 1}"
                suggestion = "Latest tag in repo: ${latestTag} → Suggested next version: ${nextPatch}"
            } else if (latestTag) {
                def base = latestTag.replaceFirst(/-.*$/, '')
                if (base ==~ /^\d+\.\d+\.\d+$/) {
                    def parts = base.tokenize('.')
                    def nextPatch = "${parts[0]}.${parts[1]}.${(parts[2] as int) + 1}"
                    suggestion = "Latest tag in repo: ${latestTag} → Suggested next version: ${nextPatch}"
                } else {
                    suggestion = "Latest tag in repo: ${latestTag} → Please use a different version tag."
                }
            } else if (imageTag ==~ /^\d+\.\d+\.\d+$/) {
                def parts = imageTag.tokenize('.')
                suggestion = "Suggested next version: ${parts[0]}.${parts[1]}.${(parts[2] as int) + 1}"
            } else {
                suggestion = 'Please use a different version tag.'
            }
            error("❌ Image already exists in registry: ${gitlabImage}\nCannot overwrite an existing image tag.\n${suggestion}")
        }
    }

    try {
        if (force) {
            echo "[docker] forceRebuild=Yes -> build from scratch, will update cache after"
        } else {
            echo "[docker] Pulling remote cache from: ${cacheImage}"
        }
        retry(3) {
            sh """#!/bin/bash
                set -e

                DOCKERFILE_PATH=""
                for f in Dockerfile dockerfile DockerFile DOCKERFILE; do
                    if [ -f "${contextDir}/\$f" ]; then
                        DOCKERFILE_PATH="${contextDir}/\$f"
                        break
                    fi
                done
                if [ -z "\$DOCKERFILE_PATH" ]; then
                    echo "❌ No Dockerfile found in ${contextDir}"
                    echo "   Tried: Dockerfile, dockerfile, DockerFile, DOCKERFILE"
                    exit 1
                fi
                echo "✅ Using Dockerfile: \$DOCKERFILE_PATH"

                docker buildx build ${noCacheFlg} \\
                    --builder ${builderName} \\
                    --provenance=false \\
                    --load \\
                    ${cacheFromFlg} \\
                    ${cacheToFlg} \\
                    --build-arg NODE_OPTIONS='${nodeOptions}' \\
                    --build-arg NEXT_MAX_WORKERS='${nextMaxWorkers}' \\
                    --build-arg BUILD_VERSION='${imageTag}' \\
                    -f \$DOCKERFILE_PATH \\
                    -t ${localTag} \\
                    ${contextDir}
            """
        }
    } finally {
        sh 'rm -f .env.production || true'
    }

    echo "Build done. Local image: ${localTag}"

    return [
        imageTag              : imageTag,
        localImage            : localTag,
        internalRegistryImage : localTag,
        gitlabRegistryImage   : gitlabImage
    ]
}

def pushToGitlabRegistry(Map config) {
    config.internalRegistryImage = config.internalRegistryImage ?: error('internalRegistryImage (source image) is required for pushToGitlabRegistry')
    config.gitlabRegistryImage   = config.gitlabRegistryImage   ?: error('gitlabRegistryImage is required for pushToGitlabRegistry')
    config.gitlabRegistryHost    = (config.gitlabRegistryHost ?: env.GITLAB_REGISTRY_HOST
                                    ?: error('[Docker] gitlabRegistryHost is required — set config.gitlab.registryHost'))
    config.gitlabDeployTokenId   = config.gitlabDeployTokenId ?: error('gitlabDeployTokenId is required for GitLab Registry login')

    // Skip login if already authenticated in call() (same credentials, same host)
    if (!config.skipLogin) {
        echo "Logging in to GitLab Registry: ${config.gitlabRegistryHost}"
        withCredentials([usernamePassword(credentialsId: config.gitlabDeployTokenId, usernameVariable: 'GITLAB_USER', passwordVariable: 'GITLAB_PASSWORD')]) {
            sh "echo \"\$GITLAB_PASSWORD\" | docker login ${config.gitlabRegistryHost} -u \"\$GITLAB_USER\" --password-stdin"
        }
    }

    echo "Tagging and pushing Docker image to GitLab Registry: ${config.gitlabRegistryImage}"
    sh "docker tag ${config.internalRegistryImage} ${config.gitlabRegistryImage}"
    sh "docker push ${config.gitlabRegistryImage}"

    echo 'Cleaning up local images...'
    sh "docker rmi ${config.gitlabRegistryImage} || true"
    if (config.internalRegistryImage && config.internalRegistryImage != config.gitlabRegistryImage) {
        sh "docker rmi ${config.internalRegistryImage} || true"
    }
}

def cleanupBaseImage(Map args = [:]) {
    def di = args.dockerInfo ?: [
        localImage           : args.localImage,
        gitlabRegistryImage  : args.gitlabRegistryImage,
        internalRegistryImage: args.internalRegistryImage
    ]

    def images = [di.localImage, di.gitlabRegistryImage, di.internalRegistryImage]
                 .findAll { it && it.trim() }

    echo "Cleaning Docker images/tags: ${images}"

    sh """
        ${images.collect { "docker rmi -f ${it} || true" }.join('\n')}
    """
}