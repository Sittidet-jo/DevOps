// vars/prepareWorkspace.groovy
def call(Map config) {
    echo "Preparing Workspace for ${config.projectType}..."
    runInDockerContext(config) {
        if (config.projectType == 'frontend') {
            echo "🌐 Frontend — Install dependencies"
            if (fileExists('yarn.lock')) {
                sh 'yarn install --frozen-lockfile'
            } else {
                sh 'npm install --no-audit --no-fund'
            }
        } else if (config.language == 'go') {
            echo "⚙️ Go — Download modules"
            sh 'go mod tidy && go mod download'
        } else {
            echo "⚙️ Python — Install dependencies"
            sh 'python --version'
            sh """
                python3 -m venv venv
                . venv/bin/activate
                pip install --upgrade pip
                pip install -r requirements.txt
            """
        }
    }
}

// ── Unit Test (called separately from 'Unit Test' stage) ─────────────────────
def runTests(Map config) {
    echo "Running Unit Tests for ${config.projectType}..."
    runInDockerContext(config) {
        if (config.projectType == 'frontend') {
            // exit 2 = no test files, exit 1 = tests failed, exit 0 = passed
            int result = sh(returnStatus: true, script: """
                TEST_FILES=\$(find . -type f \\( -name "*.test.js" -o -name "*.test.jsx" -o -name "*.test.ts" -o -name "*.test.tsx" -o -name "*.spec.js" -o -name "*.spec.ts" \\) ! -path "*/node_modules/*" ! -path "*/.next/*" | head -n 1)

                if [ -z "\$TEST_FILES" ]; then
                    echo "⚠️ No test files found."
                    exit 2
                fi

                echo "✅ Unit Test files found. Running tests..."
                if [ -f yarn.lock ]; then
                    CI=false yarn build
                    yarn test --passWithNoTests --coverage --json --outputFile=coverage.json
                else
                    CI=false npm run build
                    npm run test -- --passWithNoTests --coverage --json --outputFile=coverage.json
                fi
            """)

            if (result == 2) {
                echo '⚠️ [Frontend] No test files found — marking UNSTABLE'
                currentBuild.result = 'UNSTABLE'
            } else if (result != 0) {
                echo "⚠️ [Frontend] Tests failed (exit ${result}) — marking UNSTABLE"
                currentBuild.result = 'UNSTABLE'
            } else {
                sh '''
                    if [ -f coverage/coverage-summary.json ]; then
                        node -e "const s=require('./coverage/coverage-summary.json').total; \
console.log('📊 [Frontend] Coverage — Lines: '+s.lines.pct+'% | Branches: '+s.branches.pct+'% | Functions: '+s.functions.pct+'%')"
                    else
                        echo "📊 [Frontend] Coverage report not found"
                    fi
                '''
            }
        } else if (config.language == 'go') {
            // exit 2 = no test files, exit 1 = tests failed, exit 0 = passed
            int result = sh(returnStatus: true, script: """
                TEST_FILES=\$(find . -type f -name "*_test.go" ! -path "*/vendor/*" | head -n 1)
                if [ -z "\$TEST_FILES" ]; then
                    echo "⚠️ No *_test.go files found."
                    exit 2
                fi

                echo "✅ Unit Test files found. Running tests..."
                go test -v -coverprofile=coverage.out ./...
                go build -v ./...
            """)

            if (result == 2) {
                echo '⚠️ [Go] No test files found — marking UNSTABLE'
                currentBuild.result = 'UNSTABLE'
            } else if (result != 0) {
                echo "⚠️ [Go] Tests failed (exit ${result}) — marking UNSTABLE"
                currentBuild.result = 'UNSTABLE'
            } else {
                sh '''
                    if [ -f coverage.out ]; then
                        go tool cover -func=coverage.out | grep "^total" | \
                            awk '{print "📊 [Go] Coverage: " $3}'
                    else
                        echo "📊 [Go] Coverage report not found"
                    fi
                '''
            }
        } else {
            // exit 2 = no test files, exit 1 = tests failed, exit 0 = passed
            int result = sh(returnStatus: true, script: """
                TEST_FILES=\$(find . -type f -name "test_*.py" ! -path "*/venv/*" ! -path "*/.venv/*" | head -n 1)

                if [ -z "\$TEST_FILES" ]; then
                    echo "⚠️ No test_*.py files found."
                    exit 2
                fi

                echo "✅ Unit Test files found. Running tests..."
                . venv/bin/activate
                pip install pytest coverage

                python3 -m coverage run -m pytest
                TEST_EXIT=\$?

                if [ -f .coverage ]; then
                    echo "📊 Generating Coverage XML..."
                    python3 -m coverage xml || echo "Could not generate XML (No data)"
                fi

                exit \$TEST_EXIT
            """)

            if (result == 2) {
                echo '⚠️ [Python] No test files found — marking UNSTABLE'
                currentBuild.result = 'UNSTABLE'
            } else if (result != 0) {
                echo "⚠️ [Python] Tests failed (exit ${result}) — marking UNSTABLE"
                currentBuild.result = 'UNSTABLE'
            } else {
                sh '''
                    if [ -f coverage.xml ]; then
                        python3 -c "
import xml.etree.ElementTree as ET
root = ET.parse('coverage.xml').getroot()
rate = float(root.attrib.get('line-rate', 0)) * 100
print(f'📊 [Python] Coverage: {rate:.1f}%')
"
                    else
                        echo "📊 [Python] Coverage report not found"
                    fi
                '''
            }
        }
    }
}

// ── Lint (called separately from 'Lint' stage) ───────────────────────────────
def runLint(Map config) {
    echo "Running Lint for ${config.projectType}..."
    runInDockerContext(config) {
        if (config.projectType == 'frontend') {
            int result = sh(returnStatus: true, script: '''
                if [ ! -f .eslintrc.js ] && [ ! -f .eslintrc.json ] && [ ! -f .eslintrc.yml ] && \
                   [ ! -f .eslintrc.yaml ] && [ ! -f eslint.config.js ] && [ ! -f eslint.config.mjs ]; then
                    echo "⚠️ No ESLint config found — skipping lint"
                    exit 0
                fi
                npx eslint . --ext .js,.jsx,.ts,.tsx --max-warnings=0 2>&1 | tail -30
            ''')
            if (result != 0) {
                echo '⚠️ [Frontend] Lint failed — marking UNSTABLE'
                currentBuild.result = 'UNSTABLE'
            } else {
                echo '✅ [Frontend] Lint passed'
            }
        } else if (config.language == 'go') {
            int result = sh(returnStatus: true, script: '''
                if ! command -v golangci-lint > /dev/null 2>&1; then
                    echo "⚠️ golangci-lint not installed — skipping lint"
                    exit 0
                fi
                golangci-lint run ./... 2>&1 | tail -30
            ''')
            if (result != 0) {
                echo '⚠️ [Go] Lint failed — marking UNSTABLE'
                currentBuild.result = 'UNSTABLE'
            } else {
                echo '✅ [Go] Lint passed'
            }
        } else {
            int result = sh(returnStatus: true, script: '''
                if ! command -v ruff > /dev/null 2>&1; then
                    echo "⚠️ ruff not installed — skipping lint"
                    exit 0
                fi
                ruff check . 2>&1 | tail -30
            ''')
            if (result != 0) {
                echo '⚠️ [Python] Lint failed — marking UNSTABLE'
                currentBuild.result = 'UNSTABLE'
            } else {
                echo '✅ [Python] Lint passed'
            }
        }
    }
}

/**
 * Helper to run a closure inside a Docker container with shared cache mounts.
 */
def runInDockerContext(Map config, Closure body) {
    def uid = sh(script: 'id -u', returnStdout: true).trim()
    def gid = sh(script: 'id -g', returnStdout: true).trim()
    def jenkinsContainerId = sh(script: 'cat /etc/hostname', returnStdout: true).trim()

    def runtimeImage
    if (config.projectType == 'frontend') {
        runtimeImage = config.node?.version ?: 'node:20-alpine'
    } else {
        if (config.language == 'go') {
            runtimeImage = config.go?.version ?: 'golang:1.22-alpine'
        } else {
            runtimeImage = config.python?.version ?: 'python:3.11-alpine'
        }
    }

    def nodeOptions = config.build?.nodeOptions ?: '--max-old-space-size=2048'

    def dockerArgs = """
        -u ${uid}:${gid}
        --volumes-from ${jenkinsContainerId}
        -e PIP_CACHE_DIR=/shared-cache/pip
        -e npm_config_cache=/shared-cache/npm
        -e YARN_CACHE_FOLDER=/shared-cache/yarn
        -e GOCACHE=/shared-cache/go/build
        -e GOPATH=/shared-cache/go/path
        -e PIP_DISABLE_PIP_VERSION_CHECK=1
        -e HOME=${env.WORKSPACE}
        -e PATH=${env.WORKSPACE}/.local/bin:\$PATH
        -e NODE_OPTIONS="${nodeOptions}"
        --entrypoint=''
    """

    docker.image(runtimeImage).inside(dockerArgs) {
        body()
    }
}
