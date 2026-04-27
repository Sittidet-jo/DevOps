pipeline {
    agent any
    triggers {
        cron('0 3 * * *')  // ทุกวัน 03:00
    }
    options {
        buildDiscarder(logRotator(numToKeepStr: '7'))
        timestamps()
    }
    stages {
        stage('Remove Stopped Containers') {
            steps {
                sh 'docker container prune -f'
            }
        }
        stage('Remove Dangling Images') {
            steps {
                sh 'docker image prune -f'
            }
        }
        stage('Remove Unused Networks') {
            steps {
                sh 'docker network prune -f'
            }
        }
        stage('Prune Buildx Cache') {
            steps {
                sh '''
                    docker buildx prune \
                        --builder mybuilder \
                        --max-storage 5368709120 \
                        --force || true
                '''
            }
        }
        stage('Cleanup Old Workspaces') {
            steps {
                sh '''
                    find /var/jenkins_home/workspace \
                        -maxdepth 1 -mindepth 1 \
                        -type d -mtime +7 \
                        -exec rm -rf {} + 2>/dev/null || true
                '''
            }
        }
        stage('Disk Usage Report') {
            steps {
                sh 'docker system df'
            }
        }
    }
    post {
        failure {
            echo '❌ Cleanup failed — check logs'
        }
        success {
            echo '✅ Cleanup completed successfully'
        }
    }
}