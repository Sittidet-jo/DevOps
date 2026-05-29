// Runs inside Jenkins pod (no Docker daemon — Kaniko-based pipeline)
// Cleans: old workspaces in jenkins-home PVC + temp files
pipeline {
    agent { label 'built-in' }
    triggers {
        cron('0 3 * * *')
    }
    options {
        buildDiscarder(logRotator(numToKeepStr: '7'))
        timestamps()
    }
    stages {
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
        stage('Cleanup Temp Files') {
            steps {
                sh '''
                    find /tmp -maxdepth 1 -name "*.sh" -mtime +1 -delete 2>/dev/null || true
                    find /tmp -maxdepth 1 -name "*.zip" -mtime +1 -delete 2>/dev/null || true
                '''
            }
        }
        stage('Disk Usage Report') {
            steps {
                sh '''
                    echo "=== Jenkins Home PVC ==="
                    df -h /var/jenkins_home
                    echo ""
                    echo "=== Trivy cache PVC ==="
                    df -h /shared-cache/trivy 2>/dev/null || echo "not mounted"
                    echo ""
                    echo "=== SonarQube cache PVC ==="
                    df -h /shared-cache/sonar 2>/dev/null || echo "not mounted"
                    echo ""
                    echo "=== pip cache PVC ==="
                    df -h /shared-cache/pip 2>/dev/null || echo "not mounted"
                    echo ""
                    echo "=== Workspace top-10 largest ==="
                    du -sh /var/jenkins_home/workspace/* 2>/dev/null | sort -rh | head -10 || true
                '''
            }
        }
    }
    post {
        failure {
            echo 'Cleanup failed — check logs'
        }
        success {
            echo 'Cleanup completed successfully'
        }
    }
}
