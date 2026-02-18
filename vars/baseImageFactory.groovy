// vars/baseImageFactory.groovy

def call(Map config = [:]) {
    pipeline {
        agent any
        parameters {
            string(name: 'TARGET_IMAGES', defaultValue: 'python:3.11-alpine,node:18-alpine', description: 'List of images to ensure existence')
            booleanParam(name: 'FORCE_REBUILD', defaultValue: false, description: 'Force rebuild even if exists')
        }
        
        stages {
            stage('Process Images') {
                steps {
                    script {
                        def registry = "skywalker.inet.co.th:5050"
                        def projectPath = "devops/jenkins-shared-library"
                        def images = params.TARGET_IMAGES.split(',')

                        images.each { img ->
                            def imgName = img.trim()
                            def (lang, tag) = imgName.split(':')

                            def targetImage = "${registry}/${projectPath}/ci-${lang}:${tag}"

                            echo "🔍 Checking image: ${targetImage}..."

                            def exists = false
                            if (!params.FORCE_REBUILD) {
                                try {
                                    withCredentials([usernamePassword(credentialsId: 'GITLAB_CREDENTIALS', usernameVariable: 'USER', passwordVariable: 'PASS')]) {
                                        sh "docker pull ${targetImage} > /dev/null 2>&1"
                                        exists = true
                                        echo "✅ Image exists. Skipping..."
                                    }
                                } catch (Exception e) {
                                    exists = false
                                    echo "✨ Image not found. Will build new one."
                                }
                            }

                            if (!exists || params.FORCE_REBUILD) {
                                buildAndPush(lang, tag, targetImage)
                            }
                        }
                    }
                }
            }
        }
    }
}

def buildAndPush(String lang, String tag, String targetImage) {
    echo "🏗️ Building ${targetImage} from ${lang}:${tag}..."

    def dockerfileContent = ""

    if (lang == 'python') {
        dockerfileContent = """
            FROM python:${tag}
            RUN if [ -f /etc/alpine-release ]; then \\
                  apk update && apk add --no-cache git build-base libffi-dev openssl-dev cargo python3-dev curl bash; \\
                fi
        """
    } else if (lang == 'node') {
        dockerfileContent = """
            FROM node:${tag}
            RUN if [ -f /etc/alpine-release ]; then \\
                  apk update && apk add --no-cache git python3 make g++ bash curl; \\
                fi
        """
    } else {
        error "❌ Unsupported language: ${lang}"
    }

    writeFile file: 'Dockerfile', text: dockerfileContent

    withCredentials([usernamePassword(credentialsId: 'GITLAB_CREDENTIALS', usernameVariable: 'USER', passwordVariable: 'PASS')]) {
        sh """
            docker login skywalker.inet.co.th:5050 -u $USER -p $PASS
            docker build -t ${targetImage} .
            docker push ${targetImage}
        """
    }

    echo "🎉 Successfully pushed: ${targetImage}"
}