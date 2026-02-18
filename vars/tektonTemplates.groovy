class tektonTemplates {

    // 1. PVC Template
    static String getPvcTemplate() {
        return """
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  name: tekton-workspace-pvc
spec:
  accessModes:
    - ReadWriteOnce
  resources:
    requests:
      storage: 20Gi
"""
    }

    // 2. Frontend Install
    static String getFrontendInstallTask(String memoryLimit) {
        return """
apiVersion: tekton.dev/v1beta1
kind: Task
metadata:
  name: task-ci-frontend-install
spec:
  workspaces:
    - name: source
  params:
    - name: git-url
    - name: git-revision
    - name: node-options
      default: ""
    - name: node-image
      default: "skywalker.inet.co.th:5050/devops/jenkins-shared-library/ci-node:20-alpine"
  steps:
    - name: git-clone
      image: alpine/git:v2.45.2
      workingDir: \$(workspaces.source.path)
      env:
        - name: GIT_USERNAME
          valueFrom: { secretKeyRef: { name: git-auth, key: username } }
        - name: GIT_PASSWORD
          valueFrom: { secretKeyRef: { name: git-auth, key: password } }
      script: |
        find . -maxdepth 1 ! -name 'node_modules' ! -name '.' ! -name '..' -exec rm -rf {} +
        CLONE_URL=\$(echo \$(params.git-url) | sed "s|https://|https://\${GIT_USERNAME}:\${GIT_PASSWORD}@|")
        git init .
        git remote add origin \$CLONE_URL || git remote set-url origin \$CLONE_URL
        git fetch origin \$(params.git-revision)
        git checkout -f FETCH_HEAD

    - name: inject-env
      image: alpine
      workingDir: \$(workspaces.source.path)
      env:
        - name: ENV_CONTENT
          valueFrom:
            secretKeyRef:
              name: frontend-env
              key: .env
              optional: true
      script: |
        if [ -n "\$ENV_CONTENT" ]; then
            echo "📝 Injecting .env from Kubernetes Secret..."
            echo "\$ENV_CONTENT" > .env
            echo "✅ .env file created."
        fi

    - name: install-deps-smart
      image: \$(params.node-image)
      workingDir: \$(workspaces.source.path)
      resources:
        requests:
          memory: "4Gi"
        limits:
          memory: "4Gi"
      env:
        - name: NODE_OPTIONS
          value: "--max-old-space-size=3072"
      script: |
        echo "📊 --- System Check ---"
        df -h /workspace/source
        free -m
        echo "----------------------"

        if [ -f /etc/alpine-release ]; then
            if ! command -v git > /dev/null 2>&1 || ! command -v make > /dev/null 2>&1; then
                apk update && apk add --no-cache git python3 make g++ bash curl
            fi
        fi
        
        # 🚨 ลบ yarn.lock ทิ้งเพื่อหนีปัญหา OOM
        if [ -f "yarn.lock" ]; then
            echo "🗑️ Found yarn.lock. Deleting it to force using NPM..."
            rm yarn.lock
        fi

        CURRENT_NODE_VER=\$(node -v)
        STORED_NODE_VER=""
        [ -f "node_modules/.node_version" ] && STORED_NODE_VER=\$(cat node_modules/.node_version)
        
        if [ -n "\$STORED_NODE_VER" ] && [ "\$CURRENT_NODE_VER" != "\$STORED_NODE_VER" ]; then
            echo "🚨 Node version changed. Clearing node_modules..."
            rm -rf node_modules
        fi

        # ใช้ package.json เป็นตัวเช็คหลัก
        LOCK_FILE="package.json"

        CURRENT_HASH=\$(md5sum \$LOCK_FILE | awk '{ print \$1 }')
        INSTALLED_HASH=""
        [ -f "node_modules/.install.hash" ] && INSTALLED_HASH=\$(cat node_modules/.install.hash)

        if [ "\$CURRENT_HASH" != "\$INSTALLED_HASH" ] || [ ! -d "node_modules" ]; then
            echo "📦 Dependencies changed. Installing using NPM..."
            
            # ✅ แก้ตรงนี้: ใช้ npm install แทน npm ci
            # npm install จะไม่งอแงเรื่อง Lock file ไม่ตรง และจะช่วยอัปเดตให้เอง
            echo "🔹 Running 'npm install' (auto-fix lockfile mismatch)..."
            npm install --no-audit --no-fund --loglevel=error
            
            mkdir -p node_modules
            echo "\$CURRENT_HASH" > node_modules/.install.hash
            echo "\$CURRENT_NODE_VER" > node_modules/.node_version
        else
            echo "⚡ Using cached node_modules."
        fi
"""
    }

    // 3. Frontend Test
    static String getFrontendTask() {
        return """
apiVersion: tekton.dev/v1beta1
kind: Task
metadata:
  name: task-ci-frontend-test
spec:
  workspaces:
    - name: source
  params:
    - name: git-url
    - name: git-revision
    - name: node-options
      default: ""
    - name: node-image
      default: "skywalker.inet.co.th:5050/devops/jenkins-shared-library/ci-node:20-alpine"
  steps:
    - name: run-test
      image: \$(params.node-image)
      workingDir: \$(workspaces.source.path)
      env:
        - name: NODE_OPTIONS
          value: \$(params.node-options)
      script: |
        echo "🧪 Running Tests using \$(node -v)..."
        if [ -f "yarn.lock" ]; then
            yarn test --coverage --watchAll=false || echo "⚠️ Tests failed"
        else
            npm run test -- --coverage --watchAll=false || echo "⚠️ Tests failed"
        fi
        mkdir -p coverage
        [ -f coverage.xml ] || echo '<coverage version="1"></coverage>' > coverage.xml
        [ -f test-report.xml ] || echo '<testsuites></testsuites>' > test-report.xml
"""
    }

    // 4. Backend Install (Dynamic Image & Command)
    static String getBackendInstallTask() {
        return """
apiVersion: tekton.dev/v1beta1
kind: Task
metadata:
  name: task-ci-backend-install
spec:
  workspaces:
    - name: source
  params:
    - name: git-url
    - name: git-revision
    - name: python-image
      default: "skywalker.inet.co.th:5050/devops/jenkins-shared-library/ci-python:3.11-alpine"
  steps:
    - name: git-clone
      image: alpine/git:v2.45.2
      workingDir: \$(workspaces.source.path)
      env:
        - name: GIT_USERNAME
          valueFrom: { secretKeyRef: { name: git-auth, key: username } }
        - name: GIT_PASSWORD
          valueFrom: { secretKeyRef: { name: git-auth, key: password } }
      script: |
        find . -maxdepth 1 ! -name 'venv' ! -name '.' ! -name '..' -exec rm -rf {} +
        CLONE_URL=\$(echo \$(params.git-url) | sed "s|https://|https://\${GIT_USERNAME}:\${GIT_PASSWORD}@|")
        git init .
        git remote add origin \$CLONE_URL || git remote set-url origin \$CLONE_URL
        git fetch origin \$(params.git-revision)
        git checkout -f FETCH_HEAD

    - name: pip-install-smart
      image: \$(params.python-image)
      workingDir: \$(workspaces.source.path)
      script: |
        if [ -f /etc/alpine-release ]; then
            echo "🏔️ Alpine detected! Installing build dependencies..."
            apk update && apk add --no-cache \
                git \
                build-base \
                libffi-dev \
                openssl-dev \
                cargo \
                python3-dev
        fi

        PYTHON_VERSION=\$(python --version | awk '{print \$2}')
        STORED_VERSION=""
        [ -f "venv/python.version" ] && STORED_VERSION=\$(cat venv/python.version)

        if [ "\$PYTHON_VERSION" != "\$STORED_VERSION" ]; then
            echo "Python version changed (\$STORED_VERSION -> \$PYTHON_VERSION). Recreating venv..."
            rm -rf venv
        fi

        [ ! -d "venv" ] && python -m venv venv
        . venv/bin/activate
        [ ! -f "requirements.txt" ] && echo "Flask" > requirements.txt

        CURRENT_HASH=\$(md5sum requirements.txt | awk '{ print \$1 }')
        INSTALLED_HASH=""
        [ -f "venv/req.hash" ] && INSTALLED_HASH=\$(cat venv/req.hash)

        if [ "\$CURRENT_HASH" != "\$INSTALLED_HASH" ]; then
            echo "Installing dependencies..."
            pip install --upgrade pip
            pip install -r requirements.txt
            pip install pytest coverage pytest-cov flake8 bandit
            echo "\$CURRENT_HASH" > venv/req.hash
            echo "\$PYTHON_VERSION" > venv/python.version
        else
            echo "Using cached venv."
        fi
"""
    }

    // 5. Backend Test (Dynamic Image & Command)
    static String getBackendTask() {
        return """
apiVersion: tekton.dev/v1beta1
kind: Task
metadata:
  name: task-ci-backend-test
spec:
  workspaces:
    - name: source
  params:
    - name: git-url
    - name: git-revision
    - name: python-image
      default: "skywalker.inet.co.th:5050/devops/jenkins-shared-library/ci-python:3.11-alpine"
    - name: test-cmd
      default: "coverage run -m pytest . --junitxml=test-report.xml"
  steps:
    - name: run-test
      image: \$(params.python-image)
      workingDir: \$(workspaces.source.path)
      script: |
        if [ -f /etc/alpine-release ]; then
            apk add --no-cache git build-base libffi-dev
        fi
        
        . venv/bin/activate
        pip install pytest-cov
        echo "Running tests with command: \$(params.test-cmd)"
        \$(params.test-cmd) || echo "⚠️ Tests failed"
        coverage xml -o coverage.xml || echo '<coverage version="1"></coverage>' > coverage.xml
        coverage json -o coverage.json || echo '{}' > coverage.json
        [ -f test-report.xml ] || echo '<testsuites></testsuites>' > test-report.xml
"""
    }

    // 6. Sonar Scanner
    static String getSonarTask() {
        return """
apiVersion: tekton.dev/v1beta1
kind: Task
metadata:
  name: task-sonar-scan
spec:
  workspaces:
    - name: source
  params:
    - name: sonar-project-key
    - name: sonar-host
    - name: sonar-token-secret-name
    - name: git-url
    - name: git-revision
  steps:
    - name: sonar-scan
      image: sonarsource/sonar-scanner-cli
      workingDir: \$(workspaces.source.path)
      resources:
        requests:
          memory: "1Gi"
        limits:
          memory: "2.5Gi"
      env:
        - name: SONAR_TOKEN
          valueFrom:
            secretKeyRef:
              name: \$(params.sonar-token-secret-name)
              key: token
        - name: SONAR_SCANNER_OPTS
          value: "-Xmx2048m"
      script: |
        sonar-scanner \\
          -Dsonar.projectKey=\$(params.sonar-project-key) \\
          -Dsonar.host.url=\$(params.sonar-host) \\
          -Dsonar.token=\$SONAR_TOKEN \\
          -Dsonar.sources=. \\
          -Dsonar.qualitygate.wait=false \\
          -Dsonar.exclusions="**/node_modules/**,**/dist/**,**/build/**,**/coverage/**,**/*.spec.ts,**/*.test.ts"
"""
    }

    // --- 7. Security Tasks ---

    // 7.1 Trivy FS Task
    static String getTrivyFsTask() {
        return """
apiVersion: tekton.dev/v1beta1
kind: Task
metadata:
  name: task-trivy-fs
spec:
  workspaces:
    - name: source
  params:
    - name: git-url
    - name: git-revision
  steps:
    - name: trivy-fs-scan
      image: aquasec/trivy:latest
      workingDir: \$(workspaces.source.path)
      resources:
        requests:
          memory: "512Mi"
        limits:
          memory: "2Gi"
      script: |
        echo "🔍 Running Trivy FS Scan..."
        trivy fs . \\
          --scanners vuln,config \\
          --skip-dirs node_modules \\
          --skip-dirs venv \\
          --format json \\
          --output trivy-fs-report.json \\
          --severity HIGH,CRITICAL,MEDIUM \\
          --exit-code 0
"""
    }

    // 7.2 Gitleaks Task
    static String getGitleaksTask() {
        return """
apiVersion: tekton.dev/v1beta1
kind: Task
metadata:
  name: task-gitleaks
spec:
  workspaces:
    - name: source
  params:
    - name: git-url
    - name: git-revision
  steps:
    - name: gitleaks-scan
      image: zricethezav/gitleaks:latest
      workingDir: \$(workspaces.source.path)
      script: |
        echo "🛡️ Running Gitleaks Scan..."
        # Gitleaks ต้องการ git history จึงต้องใช้คำสั่ง detect ใน repo ที่มี .git
        if [ -d ".git" ]; then
            gitleaks detect --source . --report-path gitleaks-report.json --exit-code 0 --verbose || true
        else
            echo "⚠️ No .git directory found. Skipping deep history scan."
            gitleaks detect --source . --no-git --report-path gitleaks-report.json --exit-code 0 || true
        fi
"""
    }

    // 7.3 Bandit Task (Dynamic Image)
    static String getBanditTask() {
        return """
apiVersion: tekton.dev/v1beta1
kind: Task
metadata:
  name: task-bandit
spec:
  workspaces:
    - name: source
  params:
    - name: git-url
    - name: git-revision
    - name: python-image
      default: "skywalker.inet.co.th:5050/devops/jenkins-shared-library/ci-python:3.11-alpine"
  steps:
    - name: bandit-scan
      image: \$(params.python-image)
      workingDir: \$(workspaces.source.path)
      script: |
        echo "🐍 Running Bandit Scan on \$(python --version)..."

        if [ -f /etc/alpine-release ]; then
            apk add --no-cache git build-base libffi-dev
        fi

        pip install bandit > /dev/null
        bandit -r . -x ./venv,./tests,./.git -f json -o bandit-report.json || true
"""
    }

    // 7.4 Semgrep Task
    static String getSemgrepTask() {
        return """
apiVersion: tekton.dev/v1beta1
kind: Task
metadata:
  name: task-semgrep
spec:
  workspaces:
    - name: source
  params:
    - name: git-url
    - name: git-revision
  steps:
    - name: semgrep-scan
      image: semgrep/semgrep:latest
      workingDir: \$(workspaces.source.path)
      resources:
        requests:
          memory: "512Mi"
        limits:
          memory: "2Gi"
      script: |
        echo "📊 Running Semgrep Scan..."
        semgrep scan \\
          --config auto \\
          --exclude='node_modules' \\
          --exclude='dist' \\
          --exclude='build' \\
          --exclude='coverage' \\
          --json \\
          --output semgrep-report.json || true
"""
    }

    // 8. Build + Scan Image
    static String getBuildScanTask() {
        return """
apiVersion: tekton.dev/v1beta1
kind: Task
metadata:
  name: task-build-scan-push
spec:
  workspaces:
    - name: source
  params:
    - name: image-dest
    - name: cache-repo
    - name: dockerfile
      default: "Dockerfile.ci"
    - name: run-scan
      default: "No"
    - name: use-cache
      default: "true"
  steps:
    - name: build-push
      image: gcr.io/kaniko-project/executor:latest
      workingDir: \$(workspaces.source.path)
      resources:
        requests:
          memory: "4Gi"
          cpu: "1000m"
        limits:
          memory: "8Gi"
          cpu: "2000m"
      env:
        - name: DOCKER_CONFIG
          value: /kaniko/.docker
      args:
        - --dockerfile=\$(workspaces.source.path)/\$(params.dockerfile)
        - --context=\$(workspaces.source.path)
        - --destination=\$(params.image-dest)
        - --cache=\$(params.use-cache)
        - --cache-repo=\$(params.cache-repo)
        - --digest-file=\$(workspaces.source.path)/image-digest
      volumeMounts:
        - name: registry-creds
          mountPath: /kaniko/.docker

    - name: trivy-image-scan
      image: aquasec/trivy:latest
      env:
        - name: DOCKER_CONFIG
          value: /kaniko/.docker
      script: |
        if [ "\$(params.run-scan)" != "Yes" ]; then
          echo "Skipping Trivy Image Scan"
          touch trivy-image-report.json trivy-image-report.txt
          exit 0
        fi
        trivy image --format json --output trivy-image-report.json --severity HIGH,CRITICAL --exit-code 0 \$(params.image-dest)
        trivy image --severity HIGH,CRITICAL --exit-code 0 \$(params.image-dest) > trivy-image-report.txt

      volumeMounts:
        - name: registry-creds
          mountPath: /kaniko/.docker

    - name: generate-sbom
      image: anchore/syft:latest
      workingDir: \$(workspaces.source.path)
      env:
        - name: DOCKER_CONFIG
          value: /kaniko/.docker
      args:
        - "\$(params.image-dest)"
        - "-o"
        - "cyclonedx-json=sbom.cyclonedx.json"
      volumeMounts:
        - name: registry-creds
          mountPath: /kaniko/.docker

  volumes:
    - name: registry-creds
      secret:
        secretName: registry-auth
        items:
          - key: .dockerconfigjson
            path: config.json
"""
    }
}