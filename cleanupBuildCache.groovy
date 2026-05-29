pipeline {
    agent any
    triggers {
        cron('0 3 * * *')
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
        stage('Prune Buildx Cache (All Builders)') {
            steps {
                sh '''
                    docker buildx ls --format '{{.Name}}' 2>/dev/null | while read builder; do
                        [ -z "$builder" ] && continue
                        echo "Pruning builder: $builder"
                        docker buildx prune \
                            --builder "$builder" \
                            --filter "until=48h" \
                            --max-storage 3221225472 \
                            --force 2>/dev/null || true
                    done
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
                sh '''
                    echo "=== Docker ==="
                    docker system df
                    echo ""
                    echo "=== Host disk ==="
                    df -h /
                    echo ""
                    echo "=== Workspace top-10 largest ==="
                    du -sh /var/jenkins_home/workspace/* 2>/dev/null | sort -rh | head -10 || true
                '''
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
