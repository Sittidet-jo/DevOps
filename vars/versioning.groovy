// my-dev-ops-library/vars/versioning.groovy

def createRelease(Map config) {
  def language = (config.language ?: 'javascript').trim()
  def gitlabTokenCredentialId = config.gitlabTokenCredentialId ?: error('gitlabTokenCredentialId is required')
  def branch = (config.branch ?: config.gitlab?.sourceBranch ?: 'main').trim()
  def customVersion = (config.customVersion ?: '').trim()

  def srBranches = (config.srBranches ?: '').trim()
  def srLang = language.toLowerCase()

  echo "Running release process for language='${language}', branch='${branch}'"

  withCredentials([string(credentialsId: gitlabTokenCredentialId, variable: 'GITLAB_TOKEN')]) {
    try {
      // ---------------------------------------------------------
      // Setup Git Connection & Checkout
      // ---------------------------------------------------------
      sh """
        set -ex
        REPO_URL="\$(git config --get remote.origin.url)"
        BASE_HOST="\$(echo "\$REPO_URL" | sed -E 's#https?://##; s#/.*##')"
        git config --global url."https://oauth2:\$GITLAB_TOKEN@\${BASE_HOST}/".insteadOf "https://\${BASE_HOST}/"

        git fetch origin ${branch} --tags
        git checkout -B ${branch} origin/${branch}
      """

      // ---------------------------------------------------------
      // Check Explicit Version (Param OR Commit Msg)
      // ---------------------------------------------------------

      if (!customVersion) {
        def lastCommitMsg = sh(script: 'git log -1 --pretty=%B', returnStdout: true).trim()
        def matcher = (lastCommitMsg =~ /(?im)(?:release|bump):\s*v?(\d+\.\d+\.\d+)/)
        if (matcher.find()) {
            customVersion = matcher[0][1]
            echo "Found explicit version in commit message: ${customVersion}"
        }
      }

      if (customVersion) {
        echo "Explicit version detected: '${customVersion}'."
        def tagName = "v${customVersion}"

        def tagExists = sh(script: "git tag -l ${tagName}", returnStdout: true).trim()

        if (tagExists) {
            echo "⚠️ WARNING: Tag ${tagName} already exists in Git."
            echo "ℹ️ We will NOT overwrite the Git Tag (to preserve history)."
            echo "However, we WILL return this version to overwrite the Docker Image."

            sh "git push origin ${tagName} || true"

            return customVersion 
        }

        sh """
          git tag -a ${tagName} -m "release: ${tagName} (manual override)"
          git push origin ${tagName}
        """
        echo "Manual release created: ${tagName}"
        return customVersion
      }

      // ---------------------------------------------------------
      // Semantic Release (Automated)
      // ---------------------------------------------------------

      String prevTag = sh(returnStdout: true, script: 'git describe --tags --abbrev=0 2>/dev/null || true').trim()
      echo "Previous git tag: ${prevTag ?: '(none)'}"

      echo "No explicit version found. Running semantic-release to check for fix/feat..."

      withEnv([
        "BRANCH_NAME=${branch}",
        "GIT_BRANCH=${branch}",
        "SR_BRANCHES=${srBranches}",
        "SR_LANG=${srLang}",
        "GL_TOKEN=${env.GITLAB_TOKEN}",
        "GIT_AUTHOR_NAME=Jenkins CI Bot",
        "GIT_AUTHOR_EMAIL=ci-bot@example.com"
      ]) {
        sh '''
          set -ex

          export CI=true
          export GL_TOKEN=$GITLAB_TOKEN
          export GIT_AUTHOR_NAME="Jenkins CI Bot"
          export GIT_AUTHOR_EMAIL="ci-bot@example.com"

          REPO_URL="$(git config --get remote.origin.url)"
          BASE_HOST="$(echo "$REPO_URL" | sed -E 's#https?://##; s#/.*##')"
          git config --global url."https://gitlab-ci-token:$GITLAB_TOKEN@${BASE_HOST}/".insteadOf "https://${BASE_HOST}/"

          echo "HEAD branch: $(git rev-parse --abbrev-ref HEAD)"
          echo "BRANCH_NAME=$BRANCH_NAME  GIT_BRANCH=$GIT_BRANCH  SR_BRANCHES=${SR_BRANCHES:-'(fallback to BRANCH_NAME)'}  SR_LANG=$SR_LANG"

          echo "Running semantic-release check..."
          # ตรวจสอบว่ามี release.config.js หรือไม่ (ถ้ามี CI Setup สร้างไว้แล้วก็ใช้ได้เลย)
          if [ -f release.config.js ]; then
            echo "Using existing release.config.js"
          fi

          npx semantic-release --ci --branch "$BRANCH_NAME"
        '''
      }

      // ---------------------------------------------------------
      // Verify Result & Stop Condition
      // ---------------------------------------------------------
      
      String newTag = sh(returnStdout: true, script: 'git describe --tags --abbrev=0 2>/dev/null || true').trim()

      if (!newTag) {
         echo 'No git tags found anywhere. Defaulting to 0.0.0'
         return '0.0.0'
      }

      if (newTag == prevTag) {
        echo "========================================================="
        echo "SKIPPING BUILD: No new release triggered."
        echo "Reason: Commit does not contain 'fix', 'feat' or explicit version."
        echo "Current Tag: ${newTag}"
        echo "========================================================="
        return null
      }

      def newVersion = newTag.replaceFirst(/^v/, '')
      echo "New release successfully created: ${newVersion}"
      return newVersion

    } catch (e) {
      echo 'Release process failed.'
      error(e.toString())
    }
  }
}