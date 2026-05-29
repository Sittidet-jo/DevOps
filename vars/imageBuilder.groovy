/**
 * imageBuilder.groovy — image build via Kaniko (K8s Native, no DinD).
 *
 * call()                 — builds and pushes the image using the 'kaniko' sidecar.
 * pushToGitlabRegistry() — no-op: Kaniko pushes directly during build.
 * cleanupBaseImage()     — no-op: no local images to remove with Kaniko.
 */

@SuppressWarnings(['MethodSize', 'Instanceof'])
Map call(Map config) {
    echo "Received config in imageBuilder.call: ${config}"

    config.projectName = config.projectName ?: error('projectName is required for imageBuilder.groovy')
    config.deployEnv   = config.deployEnv   ?: error('deployEnv is required for imageBuilder.groovy')

    config.customVersion = config.customVersion ?: ''
    config.forceRebuild  = config.forceRebuild ?: 'No'

    String imageTag   = config.customVersion ? config.customVersion : "${env.BUILD_NUMBER}"
    String contextDir = config.sourcesPath ?: '.'

    Object fr = config.forceRebuild
    boolean force = false
    if (fr instanceof Boolean) {
        force = fr
    } else if (fr != null) {
        force = fr.toString().trim().equalsIgnoreCase('yes') ||
                fr.toString().trim().equalsIgnoreCase('true') ||
                fr.toString().trim() == '1' ||
                fr.toString().trim().equalsIgnoreCase('y')
    }

    String gitlabHost      = (config.gitlabRegistryHost ?: env.GITLAB_REGISTRY_HOST
                              ?: error('[imageBuilder] gitlabRegistryHost is required'))
    String gitlabImagePath = (env.GITLAB_IMAGE_PATH ?: config.gitlabImagePath
                              ?: (config.gitlab?.sourcePath) ?: config.projectName)
    String gitlabImage     = "${gitlabHost}/${gitlabImagePath}/${config.deployEnv}:${imageTag}"

    if (config.customVersion) {
        withCredentials([usernamePassword(
            credentialsId   : config.gitlabDeployTokenId,
            usernameVariable: 'GITLAB_USER',
            passwordVariable: 'GITLAB_PASSWORD'
        )]) {
            String statusCode = sh(
                script: """
                    curl -s -o /dev/null -w "%{http_code}" \\
                        -u "\$GITLAB_USER:\$GITLAB_PASSWORD" \\
                        "https://${gitlabHost}/v2/${gitlabImagePath}/${config.deployEnv}/manifests/${imageTag}"
                """,
                returnStdout: true
            ).trim()

            if (statusCode == '200') {
                String latestTag = sh(
                    script: 'git describe --tags --abbrev=0 2>/dev/null || true',
                    returnStdout: true
                ).trim().replaceFirst(/^v/, '')

                String suggestion
                if (latestTag && latestTag ==~ /^\d+\.\d+\.\d+$/) {
                    def parts = latestTag.tokenize('.')
                    def nextPatch = "${parts[0]}.${parts[1]}.${(parts[2] as int) + 1}"
                    suggestion = "Latest tag in repo: ${latestTag} → Suggested next version: ${nextPatch}"
                } else if (latestTag) {
                    String base = latestTag.replaceFirst(/-.*$/, '')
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
            } else if (statusCode != '404') {
                echo "⚠️ Registry check returned HTTP ${statusCode} — skipping check, proceeding with build"
            }
        }
    }

    String cacheRepo  = env.KANIKO_CACHE_REPO ?: ''
    String cacheFlags = force
        ? '--no-push-cache --cache=false'
        : "--cache=true ${cacheRepo ? "--cache-repo=${cacheRepo}" : ''} --cache-copy-layers=false --compressed-caching=true"

    String nodeOpts      = config.nodeOptions   ?: ''
    String maxWorkers    = config.nextMaxWorkers ?: ''
    String buildArgFlags = ''
    if (nodeOpts) {
        buildArgFlags += " --build-arg NODE_OPTIONS='${nodeOpts}'"
    }
    if (maxWorkers) {
        buildArgFlags += " --build-arg NEXT_MAX_WORKERS=${maxWorkers}"
    }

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

    String wsDir = pwd()

    withCredentials([usernamePassword(
        credentialsId  : config.gitlabDeployTokenId,
        usernameVariable: 'GITLAB_USER',
        passwordVariable: 'GITLAB_PASSWORD'
    )]) {
        sh """#!/bin/bash
            mkdir -p .kaniko-docker
            printf '{"auths":{"%s":{"auth":"%s"}}}' \
                "${gitlabHost}" \
                \$(printf '%s:%s' "\$GITLAB_USER" "\$GITLAB_PASSWORD" | base64 | tr -d '\\n') \
                > .kaniko-docker/config.json
        """
    }

    echo "[Kaniko] Building and Pushing image: ${gitlabImage}"

    container('kaniko') {
        retry(3) {
            sh """#!/bin/sh
                DOCKERFILE_PATH=""
                for f in Dockerfile dockerfile DockerFile DOCKERFILE; do
                    if [ -f "${wsDir}/${contextDir}/\$f" ]; then
                        DOCKERFILE_PATH="${wsDir}/${contextDir}/\$f"
                        break
                    fi
                done
                if [ -z "\$DOCKERFILE_PATH" ]; then
                    echo "❌ No Dockerfile found in ${wsDir}/${contextDir}"
                    echo "   Tried: Dockerfile, dockerfile, DockerFile, DOCKERFILE"
                    exit 1
                fi
                echo "✅ Using Dockerfile: \$DOCKERFILE_PATH"

                DOCKER_CONFIG=${wsDir}/.kaniko-docker \\
                /kaniko/executor \\
                    --context=dir://${wsDir}/${contextDir} \\
                    --dockerfile=\$DOCKERFILE_PATH \\
                    --destination=${gitlabImage} \\
                    ${cacheFlags} \\
                    ${buildArgFlags} \\
                    --push-retry=3 \\
                    --log-format=color \\
                    --snapshot-mode=time \\
                    --compression-level=1
            """
        }
    }

    sh 'rm -rf .kaniko-docker .env.production || true'

    echo "[Kaniko] Build and Push complete: ${gitlabImage}"

    return [
        imageTag              : imageTag,
        localImage            : gitlabImage,
        internalRegistryImage : gitlabImage,
        gitlabRegistryImage   : gitlabImage
    ]
}

@SuppressWarnings('UnusedMethodParameter')
void pushToGitlabRegistry(Map config) {
    echo '[imageBuilder] Kaniko already pushed the image — skipping.'
}

@SuppressWarnings('UnusedMethodParameter')
void cleanupBaseImage(Map args = [:]) {
    echo '[imageBuilder] No local images to clean.'
}
