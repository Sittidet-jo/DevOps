// vars/sonarqube.groovy
def call(Map config) {
    config.projectName = config.projectName ?: error('projectName is required for SonarQube call')
    config.deployEnv = config.deployEnv ?: error('deployEnv is required for SonarQube call')
    config.coverageReportPath = config.coverageReportPath ?: 'coverage.xml'
    config.sonarUserTokenCredentialId = config.sonarUserTokenCredentialId ?: error('sonarUserTokenCredentialId is required for SonarQube setup API calls')
    config.sonarTokenId = config.sonarTokenId ?: error('sonarTokenId is required for SonarQube analysis')
    config.timeoutMinutes = config.timeoutMinutes ?: 5
    config.abortPipelineOnFailure = config.abortPipelineOnFailure ?: false

    createOrUpdateProject([
        projectName: "${config.projectName}-${config.deployEnv}",
        jenkinsHost: config.jenkinsHost,
        sonarHost: config.sonarHost,
        sonarUserTokenCredentialId: config.sonarUserTokenCredentialId
    ])

    analyzeProject([
        projectName: "${config.projectName}-${config.deployEnv}",
        sonarHost: config.sonarHost,
        sonarTokenId: config.sonarTokenId,
        coverageReportPath: config.coverageReportPath
    ])

    checkQualityGate([
        projectName: "${config.projectName}-${config.deployEnv}",
        timeoutMinutes: config.timeoutMinutes,
        abortPipelineOnFailure: config.abortPipelineOnFailure
    ])
}

def createOrUpdateProject(Map config) {
    config.projectName = config.projectName ?: error('projectName is required')
    config.jenkinsHost = config.jenkinsHost ?: env.JENKINS_HOST_URL ?: org.devops.Constants.FALLBACK_JENKINS_HOST_URL
    config.sonarHost   = config.sonarHost   ?: env.SONAR_HOST_URL   ?: org.devops.Constants.FALLBACK_SONAR_HOST_URL
    config.sonarUserTokenCredentialId = config.sonarUserTokenCredentialId ?: error('sonarUserTokenCredentialId is required')

    def safeParseCurl = { String stdout ->
        def lines = (stdout ?: '').readLines()
        def codeStr = lines ? lines[-1].trim() : ''
        def code = (codeStr?.isInteger() ? codeStr.toInteger() : 0)
        def body = (lines?.size() > 1) ? lines[0..-2].join('\n') : ''
        [body: body, code: code]
    }

    def cleanedSonarHost   = config.sonarHost.replaceAll(/\/+$/, '')
    def cleanedJenkinsHost = config.jenkinsHost.replaceAll(/\/+$/, '')
    def webhookUrl = "${cleanedJenkinsHost}/sonarqube-webhook/"

    def createProjectUrl = "${cleanedSonarHost}/api/projects/create"

    echo "Configuring SonarQube Project & Webhook for: ${config.projectName}"
    echo "SonarQube URL: ${cleanedSonarHost}"
    echo "Webhook URL: ${webhookUrl}"

    withCredentials([string(credentialsId: config.sonarUserTokenCredentialId, variable: 'SONAR_TOKEN')]) {
        def projectCreationRaw = sh(
            script: """#!/bin/bash -e
                curl -sS -w "\\n%{http_code}" -X POST "${createProjectUrl}" \\
                  -u "\$SONAR_TOKEN:" \\
                  --data-urlencode "name=${config.projectName}" \\
                  --data-urlencode "project=${config.projectName}"
            """,
            returnStdout: true
        ).trim()
        def pc = safeParseCurl(projectCreationRaw)
        echo "Project API Response (HTTP ${pc.code}): ${pc.body}"
        echo "Project URL: ${cleanedSonarHost}/dashboard?id=${config.projectName}"

        def listJson = sh(
            script: """#!/bin/bash -e
            curl -sS -u "\$SONAR_TOKEN:" "${cleanedSonarHost}/api/webhooks/list?project=${config.projectName}"
            """,
            returnStdout: true
        ).trim()
        echo "📋 Existing Webhooks:\n${listJson}"

        def parsed
        try {
            parsed = readJSON(text: listJson ?: '{"webhooks":[]}')
        } catch (ignored) {
            echo '[WARN] Could not parse webhook list JSON.'
            parsed = [webhooks: []]
        }
        def allHooks = (parsed?.webhooks instanceof List) ? parsed.webhooks : []
        def expectedName = "Jenkins_${config.projectName}"
        def expectedUrl  = webhookUrl

        def matches = allHooks.findAll { it?.name == expectedName && it?.url == expectedUrl }

        if (matches.isEmpty()) {
            echo 'No matching webhook. Creating one…'
            def createRespRaw = sh(
                script: """#!/bin/bash -e
                curl -sS -w "\\n%{http_code}" -X POST "${cleanedSonarHost}/api/webhooks/create" \\
                    -u "\$SONAR_TOKEN:" \\
                    --data-urlencode "name=${expectedName}" \\
                    --data-urlencode "project=${config.projectName}" \\
                    --data-urlencode "url=${expectedUrl}"
                """,
                returnStdout: true
            ).trim()
            def cr = safeParseCurl(createRespRaw)
            echo "Create webhook (HTTP ${cr.code}): ${cr.body}"
            if (![200, 201, 204].contains(cr.code)) {
                error "❌ Failed to create webhook: HTTP ${cr.code}"
            }
        } else {
            echo "✅ Matching webhook exists (${matches.size()})"
            if (matches.size() > 1) {
                echo '🧹 Found duplicates. Deleting extras to keep exactly one.'
                def keepKey = matches.first().key
                matches.tail().each { hook ->
                    def delKey = hook.key
                    if (!delKey) return
                    def delRespRaw = sh(
                        script: """#!/bin/bash -e
                        curl -sS -w "\\n%{http_code}" -X POST "${cleanedSonarHost}/api/webhooks/delete" \\
                            -u "\$SONAR_TOKEN:" \\
                            --data-urlencode "webhook=${delKey}"
                        """,
                        returnStdout: true
                    ).trim()
                    def dr = safeParseCurl(delRespRaw)
                    echo "Delete webhook ${delKey} (HTTP ${dr.code}): ${dr.body}"
                    if (![200, 204].contains(dr.code)) {
                        echo "⚠️ Failed to delete webhook ${delKey} (HTTP ${dr.code}). Continue."
                    }
                }
                echo "✅ Deduplicated. Keeping webhook key=${keepKey}"
            }
        }
    }

    withCredentials([string(credentialsId: config.sonarUserTokenCredentialId, variable: 'SONAR_USER_TOKEN')]) {
        def host = (config.sonarHost ?: env.SONAR_HOST_URL ?: org.devops.Constants.FALLBACK_SONAR_HOST_URL).replaceAll(/\/+$/, '')
        sh """#!/bin/bash -e
            curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${host}/api/qualitygates/create" \
            --data-urlencode "name=Company-Overall-Gate" || true
        """

        sh """#!/bin/bash -e
            # Security rating must be <=2 (A/B)
            curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${host}/api/qualitygates/create_condition" \
            --data "gateName=Company-Overall-Gate" --data "metric=security_rating" --data "op=GT" --data "error=2" || true
            # Reliability rating <=2 (A/B)
            curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${host}/api/qualitygates/create_condition" \
            --data "gateName=Company-Overall-Gate" --data "metric=reliability_rating" --data "op=GT" --data "error=2" || true
            # Security Hotspots review rating <=2 (A/B)
            curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${host}/api/qualitygates/create_condition" \
            --data "gateName=Company-Overall-Gate" --data "metric=security_review_rating" --data "op=GT" --data "error=2" || true
            # Coverage >= 0%
            curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${host}/api/qualitygates/create_condition" \
            --data "gateName=Company-Overall-Gate" --data "metric=coverage" --data "op=LT" --data "error=0" || true
            # Duplications <= 10%
            curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${host}/api/qualitygates/create_condition" \
            --data "gateName=Company-Overall-Gate" --data "metric=duplicated_lines_density" --data "op=GT" --data "error=10" || true
        """

        sh """#!/bin/bash -e
            curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${host}/api/qualitygates/select" \
            --data-urlencode "projectKey=${config.projectName}" \
            --data-urlencode "gateName=Company-Overall-Gate"
        """
    }
}

def verifyWebhookExists(sonarHost, tokenEnvName, projectKey, expectedName, expectedUrl) {
    def listResponse = sh(
        script: '''#!/bin/bash -e
            curl -sS -u "$''' + tokenEnvName + ''':" "''' + sonarHost + '''/api/webhooks/list?project=''' + projectKey + '''"
        ''',
        returnStdout: true
    ).trim()

    echo "📋 Existing Webhooks:\n${listResponse}"
    if (listResponse.contains(expectedName) && listResponse.contains(expectedUrl)) {
        echo '✅ Webhook already exists with correct configuration'
    } else {
        error("❌ Existing webhook doesn't match expected configuration")
    }
}

def detectBranch() {
    def b = (env.CHANGE_TARGET ?: env.BRANCH_NAME ?: env.GIT_BRANCH ?: 'main').toString()
    return b.tokenize('/').last()
}

def analyzeProject(Map config) {
    config.projectType = config.projectType ?: error('projectType (frontend/backend) is required')
    config.projectName = config.projectName ?: error('projectName is required')
    config.sonarTokenId = config.sonarTokenId ?: error('sonarTokenId is required')
    config.sourcesPath = (config.sourcesPath ?: 'src')
    config.exclusions  = (config.exclusions  ?: '**/node_modules/**,**/dist/**,**/*.test.js,**/coverage/**')

    /* groovylint-disable-next-line UnusedVariable */
    def scannerCmd = 'sonar-scanner'
    def sonarHost = config.sonarHost ?: env.SONAR_HOST_URL ?: org.devops.Constants.FALLBACK_SONAR_HOST_URL
    def cleanedSonarHost = sonarHost.trim().replaceAll(/\/+$/, '')
    def testsPath       = (config.containsKey('testsPath') ? config.testsPath : null)
    def hasTestsDir     = (testsPath ? fileExists(testsPath) : false)
    def hasEslintReport = fileExists('eslint-report.json')
    def hasTestReport   = fileExists('test-report.xml')
    def hasCoverage     = fileExists(config.coverageReportPath)

    if (testsPath && !hasTestsDir) {
        echo "[WARN] tests folder '${testsPath}' not found → will NOT set -Dsonar.tests"
        testsPath = null
    }
    if (!hasEslintReport) echo '[INFO] eslint-report.json not found → skip eslint report'
    if (!hasTestReport)   echo '[INFO] test-report.xml not found → skip test exec report'
    if (!hasCoverage)     echo "[INFO] ${config.coverageReportPath} not found → skip coverage (will be 0%)"

    def args = [
        'sonar-scanner',
        "-Dsonar.projectKey=${config.projectName}",
        "-Dsonar.host.url=${cleanedSonarHost}",
        "-Dsonar.token=\$SONAR_TOKEN_ENV",
        "-Dsonar.sources=${config.sourcesPath}",
        "-Dsonar.exclusions=${config.exclusions ?: ''}",
        '-Dsonar.scm.disabled=true',
        '-Dsonar.sourceEncoding=UTF-8',
        '-Dsonar.javascript.node.maxspace=2048'
    ]

    def externalIssuesFile = 'reports/external-issues.json'
    if (fileExists(externalIssuesFile)) {
        def txt = readFile(externalIssuesFile)
        if (txt?.trim()) {
            try {
                def issuesReport = readJSON(text: txt)
                if (issuesReport?.issues instanceof List && !issuesReport.issues.isEmpty()) {
                    echo "[Sonar] Found ${issuesReport.issues.size()} issues → import to Sonar"
                    args += "-Dsonar.externalIssuesReportPaths=${externalIssuesFile}"
                } else {
                    echo "[Sonar] ${externalIssuesFile} is empty / no issues → skipping import"
                }
            } catch (e) {
                echo "[Sonar][WARN] ${externalIssuesFile} is not a valid JSON → skipping import (${e.message})"
            }
        } else {
            echo "[Sonar] ${externalIssuesFile} is an empty file → skipping import"
        }
    } else {
        echo "[Sonar] ${externalIssuesFile} not found → skipping import"
    }

    switch (config.projectType.toLowerCase()) {
        case 'frontend':
            if (testsPath)       args += "-Dsonar.tests=${testsPath}"
            if (hasEslintReport) args += '-Dsonar.eslint.reportPaths=eslint-report.json'
            if (hasTestReport)   args += '-Dsonar.testExecutionReportPaths=test-report.xml'
            if (hasCoverage)     args += "-Dsonar.javascript.lcov.reportPaths=${config.coverageReportPath}"
            break
        case 'backend':
            if (hasCoverage)     args += "-Dsonar.python.coverage.reportPaths=${config.coverageReportPath}"
            break
        default:
            error("Unsupported project type: ${config.projectType}")
    }

    def sonarScannerCmd = args.join(' ')
    echo "Running SonarQube analysis for ${config.projectType} project: ${config.projectName}"
    echo "Command: ${sonarScannerCmd}"

    withSonarQubeEnv('sonarqube-server') {
        withCredentials([string(credentialsId: config.sonarTokenId, variable:'SONAR_TOKEN_ENV')]) {
            def exitCode = sh(script: sonarScannerCmd, returnStatus: true)
            if (exitCode != 0) {
                sh 'echo \"\\n[DEBUG] .scannerwork content:\"; ls -la .scannerwork || true'
                error "SonarQube analysis failed (exit ${exitCode}). Stop before Quality Gate."
            }
        }
    }
}

def checkQualityGate(Map config) {
    config.projectName = config.projectName ?: error('projectName is required for checkQualityGate')
    config.timeoutMinutes = config.timeoutMinutes ?: 5
    config.abortPipelineOnFailure = (config.containsKey('abortPipelineOnFailure') ? config.abortPipelineOnFailure : false)

    echo "Waiting for SonarQube Quality Gate result for project: ${config.projectName}..."

    timeout(time: config.timeoutMinutes, unit: 'MINUTES') {
        def qg = waitForQualityGate(abortPipeline: false) 
        echo "Quality Gate status: ${qg?.status}"

        echo 'Pausing for 5 seconds to allow SonarQube to finalize measures...'
        sleep(5)

        writeSonarReportFiles([
            projectKey   : config.projectName,
            sonarHost    : config.sonarHost,
            sonarTokenId : config.sonarTokenId,
            outDir       : 'reports'
        ])

        if (qg?.status == 'OK') {
            echo "✅ Quality Gate Passed"
        } else {
            echo "❌ Quality Gate Failed/Warn: ${qg?.status}"

            if (config.abortPipelineOnFailure) {
                error "Pipeline aborted because Quality Gate failed (abortPipelineOnFailure=true)"
            }

            try {
                def userAction = input(
                    message: '⚠️ Quality Check Failed!',
                    ok: 'Submit',
                    parameters: [
                        choice(
                            name: 'Action', 
                            choices: ['Abort (Stop Pipeline)', 'Proceed (Mark Unstable)'], 
                            description: "Quality Gate status is ${qg?.status}. Choose action:"
                        )
                    ]
                )

                if (userAction == 'Abort (Stop Pipeline)') {
                    error("Pipeline aborted by user at Quality Gate.")
                } else {
                    currentBuild.result = 'UNSTABLE'
                    echo "⚠️ User chose to proceed. Marking build as UNSTABLE."
                }
            } catch(err) {
                echo "Input aborted: ${err.message}"
                error "Pipeline aborted at Quality Gate check."
            }
        }
    }
}

@NonCPS
static Map sonarMetricExplainTh() {
  return [
    qualityGate: 'ผล Quality Gate ของโปรเจกต์ (OK/WARN/ERROR/NONE) จากกฎใน Quality Gate ที่ผูกกับโปรเจกต์',
    security_rating: 'Security Rating (A–E): คุณภาพด้าน security ของโค้ด โดยอิงจาก Vulnerabilities (A ดีสุด)',
    reliability_rating: 'Reliability Rating (A–E): ความเสถียร/ความถูกต้องของโค้ด โดยอิงจาก Bugs (A ดีสุด)',
    sqale_rating: 'Maintainability Rating (A–E): ความง่ายต่อการบำรุงรักษา/เทคนิคเดบต์ (A ดีสุด)',
    security_review_rating: 'Security Hotspots Review Rating (A–E): การรีวิว/การยอมรับ Hotspots (A ดีสุด)',
    coverage: 'Coverage (%): สัดส่วนบรรทัดที่ถูก test ครอบคลุม (ขึ้นกับการส่ง report เข้า sonar)',
    lines_to_cover: 'Lines to Cover: จำนวนบรรทัดที่ sonar คาดหวังว่าจะมี coverage (ฐานในการคำนวณ %)',
    duplicated_lines_density: 'Duplications (%): สัดส่วนบรรทัดที่ซ้ำกันในโค้ด',
    ncloc: 'NCLOC: Non-Comment Lines of Code (ไม่นับ comment/blank) ใช้เป็นขนาดระบบโดยคร่าว',
    lines: 'Lines: จำนวนบรรทัดทั้งหมด (รวมทุกประเภทที่ sonar วัดได้)',
    files: 'Files: จำนวนไฟล์ที่เข้าข่ายในการวิเคราะห์',
    statements: 'Statements: จำนวน statements (ใช้กับ metric เชิงโครงสร้าง)',
    functions: 'Functions: จำนวนฟังก์ชัน',
    classes: 'Classes: จำนวนคลาส',
    complexity: 'Complexity: Cyclomatic complexity รวม/เฉลี่ย (ขึ้นกับภาษา/กฎ) ค่ายิ่งสูงยิ่งเสี่ยง',
    cognitive_complexity: 'Cognitive Complexity: ความซับซ้อนเชิงการอ่าน/ทำความเข้าใจ (ยิ่งสูงยิ่ง refactor ยาก)',
    comment_lines_density: 'Comment Density (%): สัดส่วน comment ต่อโค้ด',
    duplicated_lines: 'Duplicated Lines: จำนวนบรรทัดที่ซ้ำ',
    duplicated_blocks: 'Duplicated Blocks: จำนวนบล็อกซ้ำ',
    duplicated_files: 'Duplicated Files: จำนวนไฟล์ที่มีส่วนซ้ำ',
    ncloc_language_distribution: 'Language Distribution: สัดส่วน NCLOC แยกตามภาษา (เช่น py=123;js=45)',
    openIssues: 'Open Issues: Issues ที่ยังไม่ resolved แยกตามประเภท BUG/VULNERABILITY/CODE_SMELL',
    importantIssues: 'Important Issues: คัดมาเพื่ออ่านง่าย (ให้คะแนน severity/type + dedupe ตาม rule กันสแปม)'
  ]
}

def httpJsonWithToken(String url) {
  def raw = sh(script: """curl -sS -u "\$SONAR_TOKEN_ENV:" "${url}" """, returnStdout: true).trim()
  try {
    return readJSON(text: raw ?: '{}')
  } catch (e) {
    echo "[WARN] Failed to parse JSON from ${url}"
    echo "[DEBUG] Raw: ${raw}"
    return [:]
  }
}

def fetchAllOpenIssues(String sonarHost, String projectKey, int pageSize = 500, int hardCap = 2000) {
  // ดึงหลายหน้า: p=1..n, ps=pageSize, แต่ไม่เกิน hardCap เพื่อกันหนักเกิน
  List all = []
  int page = 1
  int total = 0

  while (true) {
    def url = "${sonarHost}/api/issues/search?componentKeys=${projectKey}&resolved=false&ps=${pageSize}&p=${page}"
    def j = httpJsonWithToken(url)
    def issues = (j?.issues instanceof List) ? j.issues : []
    if (page == 1) {
      try { total = (j?.total ?: issues.size()) as int } catch (ignore) { total = issues.size() }
    }
    all.addAll(issues)

    if (issues.isEmpty()) break
    if (all.size() >= total) break
    if (all.size() >= hardCap) {
      echo "[INFO] issues hardCap reached (${hardCap}). Truncating further pages."
      break
    }
    page++
  }
  return all
}

@NonCPS
static int sevScore(String s) {
  switch ((s ?: '').toUpperCase()) {
    case 'BLOCKER': return 5
    case 'CRITICAL': return 4
    case 'MAJOR': return 3
    case 'MINOR': return 2
    case 'INFO': return 1
    default: return 0
  }
}

@NonCPS
static int typeScore(String t) {
  switch ((t ?: '').toUpperCase()) {
    case 'VULNERABILITY': return 4
    case 'BUG': return 3
    case 'CODE_SMELL': return 1
    default: return 0
  }
}

@NonCPS
static String shorten(String s, int n) {
  def x = (s ?: '').toString().replaceAll(/[\r\n]+/, ' ').trim()
  if (x.size() <= n) return x
  return x.substring(0, Math.max(0, n - 1)) + '…'
}

@NonCPS
static List<Map> selectImportantIssues(List issues, int maxRows = 80) {
  def filtered = (issues ?: []).findAll { it ->
    def type = (it?.type ?: '').toString()
    def sev  = (it?.severity ?: '').toString()
    (type == 'VULNERABILITY') ||
    (type == 'BUG') ||
    (type == 'CODE_SMELL' && (sev == 'CRITICAL' || sev == 'MAJOR'))
  }.collect { it ->
    def score = sevScore(it?.severity?.toString()) * 10 + typeScore(it?.type?.toString())
    [
      type: it?.type,
      severity: it?.severity,
      message: shorten(it?.message?.toString(), 160),
      component: it?.component,
      line: it?.line,
      rule: it?.rule,
      score: score
    ]
  }.sort { a, b -> (b.score as int) <=> (a.score as int) }

  Map<String, Map> dedup = [:]
  filtered.each { i ->
    def key = (i.rule ?: i.message ?: 'unknown').toString()
    if (!dedup.containsKey(key)) dedup[key] = i
  }

  def out = dedup.values().toList().sort { a, b -> (b.score as int) <=> (a.score as int) }
  if (out.size() > maxRows) out = out[0..<maxRows]
  return out
}

def collectOverallSummary(Map cfg) {
  def projectKey = cfg.projectKey ?: error('projectKey is required')
  def sonarHost  = (cfg.sonarHost ?: env.SONAR_HOST_URL ?: org.devops.Constants.FALLBACK_SONAR_HOST_URL)
                    .trim().replaceAll(/\/+$/, '')

  def cardMetrics = [
    'coverage','lines_to_cover',
    'duplicated_lines_density','ncloc',
    'reliability_rating','security_rating','sqale_rating',
    'security_hotspots','security_hotspots_reviewed',
    'security_review_rating'
  ].join(',')

  def invMetrics = [
    'ncloc','lines','files',
    'statements','functions','classes',
    'complexity','cognitive_complexity',
    'comment_lines_density',
    'duplicated_lines_density',
    'duplicated_lines','duplicated_blocks','duplicated_files',
    'coverage'
  ].join(',')

  // measures (card)
  def m1 = [:]
  (httpJsonWithToken("${sonarHost}/api/measures/component?component=${projectKey}&metricKeys=${cardMetrics}")
    ?.component?.measures ?: []).each { mm -> m1[mm.metric] = (mm.value ?: mm?.periods?.getAt(0)?.value) }

  // measures (inventory)
  def m2 = [:]
  (httpJsonWithToken("${sonarHost}/api/measures/component?component=${projectKey}&metricKeys=${invMetrics}")
    ?.component?.measures ?: []).each { mm -> m2[mm.metric] = (mm.value ?: mm?.periods?.getAt(0)?.value) }

  // issues facets (count by type)
  def issuesFacet = httpJsonWithToken("${sonarHost}/api/issues/search?componentKeys=${projectKey}&resolved=false&facets=types&ps=1")
  def facets = (issuesFacet?.facets ?: []).find { it.property == 'types' }?.values ?: []
  def openByType = ['BUG':0, 'VULNERABILITY':0, 'CODE_SMELL':0]
  openByType.keySet().each { t -> openByType[t] = (facets.find { it.val == t }?.count ?: 0) as int }

  // language distribution
  def distJson = httpJsonWithToken("${sonarHost}/api/measures/component?component=${projectKey}&metricKeys=ncloc_language_distribution")
  def distStr  = (distJson?.component?.measures?.find { it.metric == 'ncloc_language_distribution' }?.value ?: '').toString().trim()

  Map<String, BigDecimal> langMap = [:]
  if (distStr) {
    distStr.split(';').findAll { it }.each { pair ->
      def kv = pair.split('=', 2)
      if (kv.size() == 2) {
        try {
          def k = kv[0].trim()
          def v = new BigDecimal(kv[1].trim())
          langMap[k] = (langMap[k] ?: BigDecimal.ZERO) + v
        } catch (ignore) {}
      }
    }
  }

  // issues (หลายหน้า) + important selection
  def allIssues = fetchAllOpenIssues(sonarHost, projectKey, 500, 2000)
  def important = selectImportantIssues(allIssues, 80)

  // quality gate (API)
  def qg = httpJsonWithToken("${sonarHost}/api/qualitygates/project_status?projectKey=${projectKey}")
  def qgStatus = (qg?.projectStatus?.status ?: 'UNKNOWN').toString()

  return [
    projectKey: projectKey,
    sonarHost: sonarHost,
    qualityGate: qgStatus,
    measures: [
      coverage: m1.coverage,
      lines_to_cover: m1.lines_to_cover,
      duplicated_lines_density: m1.duplicated_lines_density,
      ncloc: m1.ncloc,
      reliability_rating: m1.reliability_rating,
      security_rating: m1.security_rating,
      sqale_rating: m1.sqale_rating,
      security_review_rating: (m1.security_review_rating ?: m1.security_review_rating),
      security_hotspots: m1.security_hotspots,
      security_hotspots_reviewed: m1.security_hotspots_reviewed,

      // inventory-ish
      lines: m2.lines,
      files: m2.files,
      statements: m2.statements,
      functions: m2.functions,
      classes: m2.classes,
      complexity: m2.complexity,
      cognitive_complexity: m2.cognitive_complexity,
      comment_lines_density: m2.comment_lines_density,
      duplicated_lines: m2.duplicated_lines,
      duplicated_blocks: m2.duplicated_blocks,
      duplicated_files: m2.duplicated_files
    ],
    openIssueCount: openByType,
    languages: [
      raw: distStr,
      byKey: langMap
    ],
    importantIssues: important,
    explain: sonarMetricExplainTh()
  ]
}

@NonCPS
static String toLetter(Object v) {
  def s = (v ?: '').toString().replaceAll(/\.0$/, '')
  return ['1':'A','2':'B','3':'C','4':'D','5':'E'].get(s, '-')
}

@NonCPS
static String fmtPct(Object v) {
  try {
    def s = (v ?: '0').toString().trim()
    def bd = new BigDecimal(s)
    return String.format('%.1f%%', bd.doubleValue())
  } catch (ignore) {
    return '0.0%'
  }
}

@NonCPS
static String pad(String s, int w) {
  def x = (s ?: '').toString()
  if (x.size() > w) return x.substring(0, Math.max(0, w - 1)) + '…'
  return x.padRight(w, ' ')
}

@NonCPS
static String renderAsciiReport(Map rep) {
  // หัวรายงาน + สรุป + definitions + ตาราง issues สำคัญ
  def m = rep.measures ?: [:]
  def c = rep.openIssueCount ?: [:]

  def lines = []
  lines << "===== SONARQUBE REPORT ====="
  lines << "ProjectKey : ${rep.projectKey}"
  lines << "SonarHost  : ${rep.sonarHost}"
  lines << "SonarProject URL: ${rep.sonarHost}/dashboard?id=${rep.projectKey}"
  lines << "QualityGate: ${rep.qualityGate}"
  lines << ""

  lines << "== Overall Code (high-level) =="
  lines << String.format("Security        : %s open vulnerabilities   | Rating %s", (c.VULNERABILITY ?: 0), toLetter(m.security_rating))
  lines << String.format("Reliability     : %s open bugs              | Rating %s", (c.BUG ?: 0), toLetter(m.reliability_rating))
  lines << String.format("Maintainability : %s code smells            | Rating %s", (c.CODE_SMELL ?: 0), toLetter(m.sqale_rating))
  lines << String.format("Coverage        : %s (on %s lines to cover)", fmtPct(m.coverage), (m.lines_to_cover ?: '0'))
  lines << String.format("Duplications    : %s (on %s ncloc)", fmtPct(m.duplicated_lines_density), (m.ncloc ?: '0'))
  lines << String.format("SecurityHotspots: %s total, %s reviewed", (m.security_hotspots ?: '0'), (m.security_hotspots_reviewed ?: '0'))
  lines << ""

  lines << "== Inventory / Size =="
  lines << "NCLOC      : ${m.ncloc ?: '0'}"
  lines << "Lines(all) : ${m.lines ?: '0'}"
  lines << "Files      : ${m.files ?: '0'}"
  lines << "Statements : ${m.statements ?: '0'}"
  lines << "Functions  : ${m.functions ?: '0'}"
  lines << "Classes    : ${m.classes ?: '0'}"
  lines << ""
  lines << "== Complexity =="
  lines << "Complexity           : ${m.complexity ?: '0'}"
  lines << "Cognitive Complexity : ${m.cognitive_complexity ?: '0'}"
  lines << "Comment density      : ${fmtPct(m.comment_lines_density)}"
  lines << ""
  lines << "== Duplications (detail) =="
  lines << "Duplicated lines  : ${m.duplicated_lines ?: '0'}"
  lines << "Duplicated blocks : ${m.duplicated_blocks ?: '0'}"
  lines << "Duplicated files  : ${m.duplicated_files ?: '0'}"
  lines << ""

  lines << "== Language distribution (by ncloc) =="
  if (rep?.languages?.byKey && rep.languages.byKey instanceof Map && !rep.languages.byKey.isEmpty()) {
    def total = rep.languages.byKey.values().inject(BigDecimal.ZERO) { acc, v -> acc + (v as BigDecimal) }
    rep.languages.byKey.keySet().toList().sort { a, b -> (rep.languages.byKey[b] <=> rep.languages.byKey[a]) }.each { k ->
      def v = rep.languages.byKey[k] as BigDecimal
      def pct = (total > 0) ? (v * 100 / total) : BigDecimal.ZERO
      lines << String.format(" - %-8s %8s lines (%.1f%%)", k, v.toPlainString(), pct.setScale(1, BigDecimal.ROUND_HALF_UP).doubleValue())
    }
  } else {
    lines << " - (none / empty distribution)"
  }
  lines << ""

  lines << "== Metric explanations (high-level) =="
  (rep.explain ?: [:]).each { k, v ->
    lines << " - ${k}: ${v}"
  }
  lines << ""

  lines << "== Important Issues (scored + deduped) =="
  def issues = (rep.importantIssues instanceof List) ? rep.importantIssues : []
  if (issues.isEmpty()) {
    lines << "(none)"
    return lines.join('\n')
  }

  int wType=14, wSev=10, wMsg=70, wComp=55, wLine=6, wRule=32
  def border = "+" + "-"*wType + "+" + "-"*wSev + "+" + "-"*wMsg + "+" + "-"*wComp + "+" + "-"*wLine + "+" + "-"*wRule + "+"
  lines << border
  lines << "|" + pad("Type",wType) + "|" + pad("Sev",wSev) + "|" + pad("Message",wMsg) + "|" + pad("Component",wComp) + "|" + pad("Line",wLine) + "|" + pad("Rule",wRule) + "|"
  lines << border
  issues.each { it ->
    lines << "|" +
      pad((it.type ?: '-').toString(), wType) + "|" +
      pad((it.severity ?: '-').toString(), wSev) + "|" +
      pad((it.message ?: '-').toString(), wMsg) + "|" +
      pad(shorten((it.component ?: '-').toString(), wComp), wComp) + "|" +
      pad(((it.line ?: '') as String), wLine) + "|" +
      pad((it.rule ?: '-').toString(), wRule) + "|"
  }
  lines << border

  return lines.join('\n')
}

def writeSonarReportFiles(Map cfg) {
  def projectKey = cfg.projectKey ?: error('projectKey is required')
  def sonarHost  = (cfg.sonarHost ?: env.SONAR_HOST_URL).trim().replaceAll(/\/+$/, '')
  def outDir     = (cfg.outDir ?: 'reports').toString()

  sh "mkdir -p ${outDir}"
  echo '--- DEBUG: writeSonarReportFiles (single consolidated report) ---'

  withCredentials([string(credentialsId: cfg.sonarTokenId, variable: 'SONAR_TOKEN_ENV')]) {

    def report = collectOverallSummary([
      projectKey: projectKey,
      sonarHost : sonarHost,
      sonarTokenId: cfg.sonarTokenId
    ])

    writeJSON file: "${outDir}/sonar-report.json", json: report, pretty: 2
    writeJSON file: "${outDir}/sonar-report.pretty.json", json: report, pretty: 2

    def txt = renderAsciiReport(report)
    writeFile file: "${outDir}/sonar-report.txt", text: txt + "\n"

    echo "===== SonarQube Report (TXT) ====="
    def preview = txt.readLines().take(160).join('\n')
    echo preview
  }
}

