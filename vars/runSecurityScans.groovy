// vars/runSecurityScans.groovy
//
// Change from original: report_utils.py is now written to /tmp alongside each
// generator script so that `from report_utils import ...` resolves at runtime.
// All generator scripts are unchanged in their library path.

// ── Gitleaks Gate Policy ──────────────────────────────────────────────────────
@NonCPS
static Map gitleaksGatePolicy() {
    return [
        failOnLeak : false,
        criteria   : 'Secrets = 0 (FAIL: any secret found)',
    ]
}

// ── Helper: write shared utils + generator to /tmp ───────────────────────────
// Call this once before each `python3 /tmp/generate_*.py` invocation.
// The shared module is loaded from library resources just like the generators.
def writeReportScripts(String generatorResourcePath) {
    def utilsScript = libraryResource('scripts/report_utils.py')
    writeFile file: '/tmp/report_utils.py', text: utilsScript

    def genScript = libraryResource(generatorResourcePath)
    def destFile   = '/tmp/' + generatorResourcePath.tokenize('/')[-1]
    writeFile file: destFile, text: genScript

    return destFile   // returns the absolute /tmp path for use in sh blocks
}

def call(Map config) {
    def projectName = config.projectName ?: error('projectName is required')
    def deployEnv   = config.deployEnv   ?: error('deployEnv is required')
    def glPolicy    = gitleaksGatePolicy()
    
    // ดึงค่า Repo และ Branch มาเตรียมไว้
    def repoPath = config.gitlab?.sourcePath   ?: 'unknown'
    def branch   = config.gitlab?.sourceBranch ?: 'unknown'
    def repoUrl  = config.gitlab?.baseUrl ? "${config.gitlab.baseUrl}/${repoPath}" : ''

    // Download fonts once before parallel (shared /tmp)
    sh '''#!/bin/bash
        if [ ! -f /tmp/Sarabun-Regular.ttf ]; then
            curl -sL "https://github.com/google/fonts/raw/main/ofl/sarabun/Sarabun-Regular.ttf" -o /tmp/Sarabun-Regular.ttf || true
            curl -sL "https://github.com/google/fonts/raw/main/ofl/sarabun/Sarabun-Bold.ttf"    -o /tmp/Sarabun-Bold.ttf    || true
        fi
    '''

    def gitleaksGate = 'PASS'
    def trivyFsGate  = 'PASS'

    parallel(

        // ── Trivy FS ─────────────────────────────────────────────────────────
        'Trivy FS Scan': {
            echo '🔍 Running Trivy FS Scan...'

            sh '''#!/bin/bash
                mkdir -p reports/trivy/fs
                export TRIVY_CACHE_DIR=/shared-cache/trivy
                trivy image --download-db-only --cache-dir /shared-cache/trivy || true
                trivy fs \\
                    --cache-dir /shared-cache/trivy \\
                    --skip-db-update \\
                    --severity CRITICAL,HIGH,MEDIUM \\
                    --format json \\
                    --output reports/trivy/fs/trivy-fs-report.json \\
                    . || true
                trivy convert \\
                    --format table \\
                    --output reports/trivy/fs/trivy-fs-report.txt \\
                    reports/trivy/fs/trivy-fs-report.json || true
            '''

            def trivyPolicy = trivy.trivyGatePolicy(config)

            if (fileExists('reports/trivy/fs/trivy-fs-report.json')) {
                def scriptPath = writeReportScripts('scripts/generate_trivy_reports.py')
                sh """#!/bin/bash
                    export PYENV_ROOT="/opt/pyenv"
                    export PATH="\$PYENV_ROOT/bin:\$PYENV_ROOT/shims:\$PATH"
                    eval "\$(pyenv init -)"
                    export TZ="Asia/Bangkok"

                    export PROJECT_NAME="${projectName}"
                    export DEPLOY_ENV="${deployEnv}"
                    export REPO_PATH="${repoPath}"
                    export BRANCH_NAME="${branch}"
                    export REPO_URL="${repoUrl}"
                    export FONT_PATH=/tmp

                    # pip install reportlab python-docx openpyxl -q || true (Already in base image)

                    python3 ${scriptPath} \\
                        reports/trivy/fs/trivy-fs-report.json \\
                        reports/trivy/fs \\
                        "[FS Scan - Intermediate] ${trivyPolicy.criteria}"
                """
            } else {
                echo '[Trivy FS][WARN] trivy-fs-report.json not found — trivy may have failed silently. Skipping report generation.'
            }

            archiveArtifacts artifacts: [
                'reports/trivy/fs/trivy-fs-report.json',
                'reports/trivy/fs/trivy-fs-report.txt',
                'reports/trivy/fs/trivy-*.pdf',
                'reports/trivy/fs/trivy-*.docx',
                'reports/trivy/fs/trivy-*.xlsx',
            ].join(', '), allowEmptyArchive: true

            if (fileExists('reports/trivy/fs/trivy-fs-report.json')) {
                def report = readJSON file: 'reports/trivy/fs/trivy-fs-report.json'
                int critical = 0, high = 0
                (report.Results ?: []).each { result ->
                    (result.Vulnerabilities ?: []).each { v ->
                        def sev = (v.Severity ?: '').toUpperCase()
                        if (sev == 'CRITICAL') critical++
                        else if (sev == 'HIGH') high++
                    }
                }
                echo "[Trivy FS] Summary: CRITICAL=${critical}, HIGH=${high}"
                boolean fsFail = (critical > trivyPolicy.critical_threshold) || (high > trivyPolicy.high_threshold)
                if (fsFail) {
                    echo "[Trivy FS] ⚠️ Gate FAILED: CRITICAL=${critical} (≤${trivyPolicy.critical_threshold}), HIGH=${high} (≤${trivyPolicy.high_threshold})"
                    trivyFsGate = 'FAIL'
                } else {
                    echo '[Trivy FS] ✅ Gate PASSED'
                }
            } else {
                echo '[Trivy FS][WARN] Report not found — treating as PASS'
            }
        },

        // ── Gitleaks ──────────────────────────────────────────────────────────
        'Gitleaks Scan': {
            echo '🔍 Running Gitleaks...'
            sh 'mkdir -p reports/gitleaks'
            docker.image('zricethezav/gitleaks:latest').inside("--entrypoint=''") {
                sh 'gitleaks detect --source . -v --report-path reports/gitleaks/gitleaks-report.json --no-git || true'
            }

            def leakCount = 0
            if (fileExists('reports/gitleaks/gitleaks-report.json')) {
                def glReport = readJSON file: 'reports/gitleaks/gitleaks-report.json'
                leakCount = (glReport instanceof List) ? glReport.size() : 0
            }
            echo "[Gitleaks] Gate: ${glPolicy.criteria} — found ${leakCount} secrets"

            def scriptPath = writeReportScripts('scripts/generate_gitleaks_reports.py')

            sh """#!/bin/bash
                export PYENV_ROOT="/opt/pyenv"
                export PATH="\$PYENV_ROOT/bin:\$PYENV_ROOT/shims:\$PATH"
                eval "\$(pyenv init -)"
                export TZ="Asia/Bangkok"
                
                export PROJECT_NAME="${projectName}" 
                export DEPLOY_ENV="${deployEnv}" 
                export REPO_PATH="${repoPath}"
                export BRANCH_NAME="${branch}"
                export REPO_URL="${repoUrl}"
                export FONT_PATH=/tmp 
                
                pip install reportlab python-docx openpyxl -q || true
                
                python3 ${scriptPath} \\
                    reports/gitleaks/gitleaks-report.json \\
                    reports/gitleaks
            """

            archiveArtifacts artifacts: [
                'reports/gitleaks/gitleaks-*.pdf',
                'reports/gitleaks/gitleaks-*.docx',
                'reports/gitleaks/gitleaks-*.xlsx',
                'reports/gitleaks/gitleaks-report.json'
            ].join(', '), allowEmptyArchive: true

            if (leakCount > 0) {
                echo "[Gitleaks] ⚠️ Gate FAILED: ${leakCount} secrets found."
                gitleaksGate = 'FAIL'
            } else {
                echo '[Gitleaks] ✅ Gate PASSED: No secrets found.'
            }
        },

        // ── SonarQube ─────────────────────────────────────────────────────────
        'SonarQube': {
            echo '📡 Running SonarScanner...'
            sonarqube.createOrUpdateProject([
                projectName               : projectName,
                deployEnv                 : deployEnv,
                sonarUserTokenCredentialId: config.sonarUserTokenCredentialId
            ])
            sonarqube.analyzeProject([
                projectName       : projectName,
                deployEnv         : deployEnv,
                language          : config.language,
                projectType       : config.projectType,
                sourcesPath       : config.sourcesPath,
                exclusions        : config.exclusions,
                sonarTokenId      : config.sonarTokenId,
                python            : config.python,
                pythonVersion     : config.pythonVersion,
                dockerImage       : config.dockerImage,
                node              : config.node,
                nodeVersion       : config.nodeVersion,
                coverageReportPath: config.coverageReportPath,
                reports           : config.reports,
            ])
        }
    )

    return [
        gitleaks : gitleaksGate,
        trivyFs  : trivyFsGate,
    ]
}