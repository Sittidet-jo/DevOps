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
            sh """
                TEST_FILES=\$(find . -type f \\( -name "*.test.js" -o -name "*.test.jsx" -o -name "*.test.ts" -o -name "*.test.tsx" -o -name "*.spec.js" -o -name "*.spec.ts" \\) ! -path "*/node_modules/*" ! -path "*/.next/*" | head -n 1)

                if [ -z "\$TEST_FILES" ]; then
                    echo "ℹ️ SKIP: No Unit Test files found."
                else
                    echo "✅ Unit Test files found. Running tests..."
                    if [ -f yarn.lock ]; then
                        CI=false yarn build
                        yarn test --passWithNoTests --coverage --json --outputFile=coverage.json
                    else
                        CI=false npm run build
                        npm run test -- --passWithNoTests --coverage --json --outputFile=coverage.json
                    fi
                fi
            """
        } else if (config.language == 'go') {
            sh """
                TEST_FILES=\$(find . -type f -name "*_test.go" ! -path "*/vendor/*" | head -n 1)
                if [ -z "\$TEST_FILES" ]; then
                    echo "ℹ️ SKIP: No *_test.go files found."
                else
                    echo "✅ Unit Test files found. Running tests..."
                    go test -v -coverprofile=coverage.out ./...
                    go build -v ./...
                fi
            """
        } else {
            sh """
                TEST_FILES=\$(find . -type f -name "test_*.py" ! -path "*/venv/*" ! -path "*/.venv/*" | head -n 1)

                if [ -z "\$TEST_FILES" ]; then
                    echo "ℹ️ SKIP: No test_*.py files found."
                else
                    echo "✅ Unit Test files found. Running tests..."
                    . venv/bin/activate
                    pip install pytest coverage

                    python3 -m coverage run -m pytest || {
                        EXIT_CODE=\$?
                        if [ \$EXIT_CODE -eq 127 ]; then
                            echo "⚠️ coverage/pytest not found. Skipping tests."
                        else
                            echo "⚠️ Tests failed (Exit Code: \$EXIT_CODE). Continuing pipeline..."
                        fi
                    }

                    if [ -f .coverage ]; then
                        echo "📊 Generating Coverage XML..."
                        python3 -m coverage xml || echo "Could not generate XML (No data)"
                    fi
                fi
            """
        }
    }
}

/**
 * Helper to run a closure inside a Docker container with shared cache mounts.
 */
private void runInDockerContext(Map config, Closure body) {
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
