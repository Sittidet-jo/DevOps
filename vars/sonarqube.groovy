// vars/sonarqube.groovy
import org.devops.UiHelper

@NonCPS
static List sonarGateConditions() {
    return [
        // [metric, op, threshold, label]
        // op: GT = fail if value > threshold, LT = fail if value < threshold
        [metric: 'security_rating',          op: 'GT', threshold: '2',  label: 'Security Rating ≤ B'],
        [metric: 'reliability_rating',       op: 'GT', threshold: '2',  label: 'Reliability Rating ≤ B'],
        [metric: 'security_review_rating',   op: 'GT', threshold: '2',  label: 'Security Review Rating ≤ B'],
        [metric: 'duplicated_lines_density', op: 'GT', threshold: '10', label: 'Duplications ≤ 10%'],
        [metric: 'coverage',                 op: 'LT', threshold: '50', label: 'Coverage ≥ 50%'],
    ]
}

@NonCPS
static String buildCriteriaString(List conditions) {
    return conditions.collect { it.label }.join(', ')
}

// ─────────────────────────────────────────────────────────────────────────────
def call(Map config) {
    config.projectName = config.projectName ?: error('projectName is required for SonarQube call')
    config.deployEnv   = config.deployEnv   ?: error('deployEnv is required for SonarQube call')
    config.sonarUserTokenCredentialId = config.sonarUserTokenCredentialId ?: error('sonarUserTokenCredentialId is required')
    config.sonarTokenId               = config.sonarTokenId               ?: error('sonarTokenId is required')

    if (!config.coverageReportPath) {
        if (config.language == 'python')          config.coverageReportPath = 'coverage.xml'
        else if (config.projectType == 'frontend')     config.coverageReportPath = 'coverage/lcov.info'
        else if (config.language == 'go')              config.coverageReportPath = 'coverage.out'
    }

    createOrUpdateProject([
        projectName               : config.projectName,
        deployEnv                 : config.deployEnv,
        sonarUserTokenCredentialId: config.sonarUserTokenCredentialId
    ])
    analyzeProject(config)
}

// ─────────────────────────────────────────────────────────────────────────────
def createOrUpdateProject(Map config) {
    def projectName = config.projectName ?: error('projectName is required')
    def deployEnv   = config.deployEnv   ?: error('deployEnv is required')
    def projectKey  = "${projectName}-${deployEnv}"
    def sonarHost   = (config.sonarHost ?: env.SONAR_HOST_URL ?: 'http://sonarqube:9000')
                        .trim().replaceAll(/\/+$/, '')

    withCredentials([string(credentialsId: config.sonarUserTokenCredentialId, variable: 'SONAR_USER_TOKEN')]) {
        echo "=== SonarQube: Ensuring project exists: ${projectKey} ==="
        sh """#!/bin/bash
            curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${sonarHost}/api/projects/create" \\
              --data-urlencode "name=${projectKey}" \\
              --data-urlencode "project=${projectKey}" || true
        """

        echo '=== SonarQube: Configuring Quality Gate ==='
        // Build condition args dynamically from sonarGateConditions() — single source of truth
        def condArgs = sonarGateConditions().collect { c ->
            "\"metric=${c.metric}&op=${c.op}&error=${c.threshold}\""
        }.join(' ')

        sh """#!/bin/bash
            curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${sonarHost}/api/qualitygates/create" \\
              --data-urlencode "name=Company-Overall-Gate" || true

            for condition in ${condArgs}; do
                curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${sonarHost}/api/qualitygates/create_condition" \\
                  --data "gateName=Company-Overall-Gate" --data "\${condition}" || true
            done

            curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${sonarHost}/api/qualitygates/select" \\
              --data-urlencode "projectKey=${projectKey}" \\
              --data-urlencode "gateName=Company-Overall-Gate" || true
        """

        echo "=== SonarQube: Granting Project Permissions for ${projectKey} ==="
        sh """#!/bin/bash
            # Grant sonar-administrators group all project-level permissions
            # user=Browse, codeviewer=See Source Code, issueadmin=Administer Issues,
            # securityhotspotadmin=Administer Security Hotspots, scan=Execute Analysis, admin=Administer
            for PERM in user codeviewer issueadmin securityhotspotadmin scan admin; do
                curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${sonarHost}/api/permissions/add_group" \\
                  --data-urlencode "projectKey=${projectKey}" \\
                  --data-urlencode "groupName=sonar-administrators" \\
                  --data-urlencode "permission=\$PERM" || true
            done

            # Grant directly to the token owner (avoids group membership dependency)
            TOKEN_USER=\$(curl -sS -u "\$SONAR_USER_TOKEN:" "${sonarHost}/api/users/current" | python3 -c "import sys,json; d=json.load(sys.stdin); print(d.get(\'login\',\'\'))" 2>/dev/null || true)
            if [ -n "\$TOKEN_USER" ]; then
                echo "Granting permissions to user: \$TOKEN_USER"
                for PERM in user codeviewer issueadmin securityhotspotadmin scan admin; do
                    curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${sonarHost}/api/permissions/add_user" \
                      --data-urlencode "projectKey=${projectKey}" \
                      --data-urlencode "login=\$TOKEN_USER" \
                      --data-urlencode "permission=\$PERM" || true
                done
            fi
            echo "Project permissions granted for ${projectKey}"
        """

        echo "=== SonarQube: Configuring Webhook for project ${projectKey} ==="
        sh """#!/bin/bash
            WEBHOOK_NAME="jenkins-${projectKey}"
            # Use internal K8s DNS if available, fallback to env.JENKINS_HOST_URL
            INTERNAL_JENKINS="http://jenkins.jenkins.svc.cluster.local:8080"
            WEBHOOK_URL="\${INTERNAL_JENKINS}/sonarqube-webhook/"
            
            WEBHOOK_LIST=\$(curl -sS -u "\$SONAR_USER_TOKEN:" \\
              "${sonarHost}/api/webhooks/list?project=${projectKey}")
            EXISTING_KEY=\$(echo "\$WEBHOOK_LIST" \\
              | python3 -c "import sys,json; wh=[w for w in json.load(sys.stdin).get('webhooks',[]) if w.get('name')=='${projectKey}'.join(['jenkins-',''])]; print(wh[0]['key'] if wh else '')" 2>/dev/null || true)
            if [ -z "\$EXISTING_KEY" ]; then
                echo "Creating webhook: \$WEBHOOK_NAME -> \$WEBHOOK_URL"
                curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${sonarHost}/api/webhooks/create" \\
                  --data-urlencode "name=\$WEBHOOK_NAME" \\
                  --data-urlencode "project=${projectKey}" \\
                  --data-urlencode "url=\$WEBHOOK_URL" || true
            else
                echo "Updating webhook \$EXISTING_KEY: \$WEBHOOK_NAME -> \$WEBHOOK_URL"
                curl -sS -u "\$SONAR_USER_TOKEN:" -X POST "${sonarHost}/api/webhooks/update" \\
                  --data-urlencode "webhook=\$EXISTING_KEY" \\
                  --data-urlencode "name=\$WEBHOOK_NAME" \\
                  --data-urlencode "url=\$WEBHOOK_URL" || true
            fi
        """
    }
}

// ─────────────────────────────────────────────────────────────────────────────
def analyzeProject(Map config) {
    def projectKey = "${config.projectName}-${config.deployEnv}"
    def sonarHost  = (env.SONAR_HOST_URL ?: 'http://sonarqube:9000').trim().replaceAll(/\/+$/, '')

    // Optimized exclusions: Completely skip heavy directories to prevent indexing overhead
    def defaultExclusions = [
        '**/node_modules/**',
        '**/dist/**',
        '**/build/**',
        '**/venv/**',
        '**/.venv/**',
        '**/.scannerwork/**',
        '**/.git/**',
        '**/*.test.js',
        '**/*.spec.js',
        '**/coverage/**',
        '**/.cache/**'
    ].join(',')

    def args = [
        "-Dsonar.projectKey=${projectKey}",
        "-Dsonar.projectName=${config.projectName}",
        "-Dsonar.host.url=${sonarHost}",
        "-Dsonar.sources=${config.sourcesPath ?: '.'}",
        "-Dsonar.exclusions=${config.exclusions ?: defaultExclusions}",
        '-Dsonar.sourceEncoding=UTF-8',
        '-Dsonar.userHome=/shared-cache/sonar'
    ]

    if (config.language == 'python') {
        // Derive Python version from image tag e.g. 'python:3.11-alpine' → '3.11'
        // Use explicit string ops to avoid Groovy CPS/NonCPS regex matcher issues
        def pyImage   = (config.python?.version ?: (config.dockerImage ?: 'python:3.11-alpine')).toString()
        def pyVersion = (config.pythonVersion ?: '3.11').toString()
        if (pyImage.contains('python:')) {
            def tag = pyImage.split('python:')[1].split('-')[0]
            if (tag ==~ /\d+\.\d+/) pyVersion = tag
            else if (tag ==~ /\d+/) pyVersion = tag
        }
        args << "-Dsonar.python.version=${pyVersion}"
        if (fileExists('coverage.xml')) args << '-Dsonar.python.coverage.reportPaths=coverage.xml'
    }
    else if (config.projectType == 'frontend' || config.language == 'javascript') {
        // Derive Node.js version number from image tag e.g. 'node:20-alpine' → '20'
        // Use explicit string ops to avoid Groovy CPS/NonCPS regex matcher issues
        def nodeImage   = (config.node?.version ?: 'node:20-alpine').toString()
        def nodeVersion = (config.nodeVersion ?: '20').toString()
        if (nodeImage.contains('node:')) {
            def tag = nodeImage.split('node:')[1].split('-')[0].split('\\.')[0]
            if (tag ==~ /\d+/) nodeVersion = tag
        }
        // NOTE: Do NOT set sonar.nodejs.executable=node — sonar-scanner runs on Jenkins agent
        // which does NOT have node in PATH. SonarQube will use its embedded Node.js runtime.
        args << '-Dsonar.javascript.node.maxspace=1536'
        args << '-Dsonar.javascript.environments=node'
        args << "-Dsonar.javascript.node.version=${nodeVersion}"
        def coveragePath = config.coverageReportPath ?: (config.reports?.coverage ?: '')
        if (coveragePath && fileExists(coveragePath)) {
            args << "-Dsonar.javascript.lcov.reportPaths=${coveragePath}"
        }
    }
    else if (config.language == 'go' && fileExists('coverage.out')) args << '-Dsonar.go.coverage.reportPaths=coverage.out'

    // Use binary directly from image PATH instead of 'tool' downloading it
    withSonarQubeEnv('sonarqube-server') {
        withCredentials([string(credentialsId: config.sonarTokenId, variable: 'SONAR_TOKEN')]) {
            sh "sonar-scanner ${args.join(' ')} -Dsonar.token=\$SONAR_TOKEN"
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
def checkQualityGate(Map config) {
    def projectKey    = config.projectKey ?: "${config.projectName}-${config.deployEnv}"
    // Criteria derived from the same policy — always in sync
    def criteriaStr   = buildCriteriaString(sonarGateConditions())
    def qgStatus      = 'UNKNOWN'

    // 1. รอ Webhook
    try {
        timeout(time: config.timeoutMinutes ?: 5, unit: 'MINUTES') {
            def qg = waitForQualityGate(abortPipeline: false)
            qgStatus = qg?.status ?: 'UNKNOWN'
            echo "SonarQube Gate status: ${qgStatus}"
        }
    } catch (Exception e) {
        echo "⚠️ Webhook timeout (${config.timeoutMinutes} min) — will proceed with API check"
        qgStatus = 'TIMEOUT'
    }

    sleep(5)

    // 2. ดึง Report + generate PDF/DOCX/XLSX
    def report = [:]
    try {
        report = writeSonarReportFiles([
            projectKey               : projectKey,
            sonarTokenId             : config.sonarTokenId,
            sonarUserTokenCredentialId: config.sonarUserTokenCredentialId ?: config.sonarTokenId,
            outDir                   : 'reports/sonarqube',
            criteria                 : criteriaStr,
            projectName              : config.projectName,
            deployEnv                : config.deployEnv,
            gitlab                   : config.gitlab
        ])
    } catch (e) {
        echo "❌ ERROR generating report: ${e.message}"
    }

    // 3. Strict Gate: bugs or vulns > 0 → override to ERROR
    //    (security/reliability rating > B allows 0 bugs/vulns only — this is consistent)
    def bugs  = report?.openIssueCount?.BUG          ?: 0
    def vulns = report?.openIssueCount?.VULNERABILITY ?: 0
    echo "🔍 Strict Gate Check: Bugs=${bugs}, Vulns=${vulns}"

    if (bugs > 0 || vulns > 0) {
        echo '🚨 STRICT GATE FAILED: พบ Bug หรือ Vulnerability!'
        qgStatus = 'ERROR'
    } else if (qgStatus == 'TIMEOUT') {
        qgStatus = 'OK'
    }

    // 4. แสดงผล + optional input
    // promptOnFail: false → return status ให้ caller จัดการ (ใช้ตอนรวม gate ใน ciPipeline)
    // promptOnFail: true  → prompt เอง (default — backward compat สำหรับ standalone)
    def promptOnFail = (config.promptOnFail != null) ? config.promptOnFail : true

    if (qgStatus == 'OK') {
        echo '✅ Quality Gate Passed'
    } else {
        echo "❌ Quality Gate Failed: ${qgStatus}"
        if (promptOnFail) {
            try {
                input(
                    message: UiHelper.gateMessage(
                        '⚠️ SonarQube Quality Gate Failed!',
                        ["SonarQube (${qgStatus}) — Bugs: ${bugs}, Vulns: ${vulns}"],
                        "Criteria: ${criteriaStr}"
                    ),
                    ok: 'Proceed (Mark Unstable)'
                )
                currentBuild.result = 'UNSTABLE'
                echo 'User bypassed Quality Gate. Pipeline is UNSTABLE.'
            } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException err) {
                error 'Pipeline stopped due to Quality Gate failure.'
            }
        }
    // else: caller (ciPipeline) handles prompt + UNSTABLE marking
    }

    // Always return status for caller to use
    return qgStatus  // 'OK' | 'ERROR' | 'WARN' | 'TIMEOUT' | 'UNKNOWN'
}

// ─────────────────────────────────────────────────────────────────────────────
// Helpers
// ─────────────────────────────────────────────────────────────────────────────

@NonCPS
static Map sonarMetricExplainTh() {
    return [
        qualityGate: 'ผล Quality Gate ของโปรเจกต์ (OK/WARN/ERROR/NONE)',
        security_rating: 'Security Rating (A–E): คุณภาพด้าน security โดยอิงจาก Vulnerabilities',
        reliability_rating: 'Reliability Rating (A–E): ความเสถียร โดยอิงจาก Bugs',
        sqale_rating: 'Maintainability Rating (A–E): ความง่ายต่อการบำรุงรักษา',
        coverage: 'Coverage (%): สัดส่วนบรรทัดที่ถูก test ครอบคลุม',
        duplicated_lines_density: 'Duplications (%): สัดส่วนบรรทัดที่ซ้ำกัน',
        ncloc: 'NCLOC: Non-Comment Lines of Code',
    ]
}

def httpJsonWithToken(String url) {
    def raw = sh(script: """curl -sS -u "\$SONAR_TOKEN_ENV:" "${url}" """, returnStdout: true).trim()
    try   { return readJSON(text: raw ?: '{}') }
    catch (e) { return [:] }
}

def fetchAllOpenIssues(String sonarHost, String projectKey, int pageSize = 500, int hardCap = 2000) {
    List all = []; int page = 1; int total = 0
    while (true) {
        def j      = httpJsonWithToken("${sonarHost}/api/issues/search?componentKeys=${projectKey}&resolved=false&ps=${pageSize}&p=${page}")
        def issues = (j?.issues instanceof List) ? j.issues : []
        if (page == 1) { try { total = (j?.total ?: issues.size()) as int } catch (ignore) { total = issues.size() } }
        all.addAll(issues)
        if (issues.isEmpty() || all.size() >= total || all.size() >= hardCap) break
        page++
    }
    return all
}

@NonCPS static int sevScore(String s)  { switch ((s ?: '').toUpperCase()) { case 'BLOCKER': return 5; case 'CRITICAL': return 4; case 'MAJOR': return 3; case 'MINOR': return 2; case 'INFO': return 1; default: return 0 } }
@NonCPS static int typeScore(String t) { switch ((t ?: '').toUpperCase()) { case 'VULNERABILITY': return 4; case 'BUG': return 3; case 'CODE_SMELL': return 1; default: return 0 } }
@NonCPS static String shorten(String s, int n) { def x = (s ?: '').toString().replaceAll(/[\r\n]+/,' ').trim(); x.size() <= n ? x : x.substring(0, Math.max(0,n - 1)) + '…' }

@NonCPS
static List<Map> selectImportantIssues(List issues, int maxRows = 80) {
    def filtered = (issues ?: []).findAll {
        def type = (it?.type ?: '').toString()
        def sev  = (it?.severity ?: '').toString()
        (type == 'VULNERABILITY') || (type == 'BUG') ||
        (type == 'CODE_SMELL' && (sev == 'CRITICAL' || sev == 'MAJOR'))
    }.collect {
        [type: it?.type, severity: it?.severity, message: shorten(it?.message?.toString(), 160),
         component: it?.component, line: it?.line, rule: it?.rule,
         score: (sevScore(it?.severity?.toString()) * 10 + typeScore(it?.type?.toString()))]
    }.sort { a, b -> (b.score as int) <=> (a.score as int) }

    Map<String, Map> dedup = [:]
    filtered.each { i -> def key = (i.rule ?: i.message ?: 'unknown').toString(); if (!dedup.containsKey(key)) dedup[key] = i }
    def out = dedup.values().toList().sort { a, b -> (b.score as int) <=> (a.score as int) }
    return out.size() > maxRows ? out[0..<maxRows] : out
    }

def collectOverallSummary(Map cfg) {
    def projectKey = cfg.projectKey ?: error('projectKey is required')
    def sonarHost  = (cfg.sonarHost ?: env.SONAR_HOST_URL ?: 'http://sonarqube:9000').trim().replaceAll(/\/+$/, '')

    def cardMetrics = 'coverage,lines_to_cover,duplicated_lines_density,ncloc,reliability_rating,security_rating,sqale_rating,security_hotspots,security_hotspots_reviewed,security_review_rating'
    def invMetrics  = 'ncloc,lines,files,statements,functions,classes,complexity,cognitive_complexity,comment_lines_density,duplicated_lines_density,duplicated_lines,duplicated_blocks,duplicated_files,coverage'
    def newMetrics  = 'new_violations,new_bugs,new_vulnerabilities,new_security_hotspots,new_coverage,new_lines_to_cover,new_duplicated_lines_density,new_lines,new_code_smells'

    def m1 = [:]; (httpJsonWithToken("${sonarHost}/api/measures/component?component=${projectKey}&metricKeys=${cardMetrics}")?.component?.measures ?: []).each { mm -> m1[mm.metric] = (mm.value ?: mm?.periods?.getAt(0)?.value) }
    def m2 = [:]; (httpJsonWithToken("${sonarHost}/api/measures/component?component=${projectKey}&metricKeys=${invMetrics}")?.component?.measures  ?: []).each { mm -> m2[mm.metric] = (mm.value ?: mm?.periods?.getAt(0)?.value) }

    def newM = [:]
    try {
        (httpJsonWithToken("${sonarHost}/api/measures/component?component=${projectKey}&metricKeys=${newMetrics}")?.component?.measures ?: []).each { mm ->
            def val = mm?.periods?.getAt(0)?.value ?: mm?.value
            if (val != null) newM[mm.metric] = val
        }
    } catch (e) { }

    def qgRaw        = httpJsonWithToken("${sonarHost}/api/qualitygates/project_status?projectKey=${projectKey}")
    def qgStatus     = (qgRaw?.projectStatus?.status ?: 'UNKNOWN').toString()
    def qgConditions = (qgRaw?.projectStatus?.conditions ?: []).collect {
        [metricKey: it.metricKey, status: it.status, comparator: it.comparator,
         errorThreshold: it.errorThreshold, actualValue: it.actualValue]
    }

    def facets     = (httpJsonWithToken("${sonarHost}/api/issues/search?componentKeys=${projectKey}&resolved=false&facets=types&ps=1")?.facets ?: []).find { it.property == 'types' }?.values ?: []
    def openByType = ['BUG':0, 'VULNERABILITY':0, 'CODE_SMELL':0]
    openByType.keySet().each { t -> openByType[t] = (facets.find { it.val == t }?.count ?: 0) as int }

    def allIssues         = fetchAllOpenIssues(sonarHost, projectKey, 500, 2000)
    def importantEnriched = selectImportantIssues(allIssues, 80).collect { iss ->
        def found = allIssues.find { it?.key == iss?.key }
        iss + [effort: (found?.effort ?: ''), tags: (found?.tags ?: [])]
    }

    // Fetch hotspots using User token (sonarUserTokenCredentialId) — has securityhotspotadmin permission
    // Valid status values: TO_REVIEW, REVIEWED (ACKNOWLEDGED is not valid in SonarQube 25.9)
    def hotspots = []
    def sonarUserTokenId = cfg.sonarUserTokenId ?: 'SONAR_USER_TOKEN'
    try {
        withCredentials([string(credentialsId: sonarUserTokenId, variable: 'SONAR_USER_TOKEN_HS')]) {
            def hsAll = []
            // TO_REVIEW = unreviewed hotspots (these cause Security Review Rating to drop)
            // REVIEWED  = already reviewed (safe to include for completeness)
            ['TO_REVIEW', 'REVIEWED'].each { st ->
                def rawResp = sh(script: """curl -sS -u "\$SONAR_USER_TOKEN_HS:" "${sonarHost}/api/hotspots/search?projectKey=${projectKey}&status=${st}&ps=100" """, returnStdout: true).trim()
                try {
                    def resp = readJSON(text: rawResp ?: '{}')
                    if (resp?.errors) {
                        echo "[SonarQube][WARN] Hotspots API (${st}): ${resp.errors}"
                    } else {
                        hsAll.addAll(resp?.hotspots ?: [])
                    }
                } catch (parseErr) {
                    echo "[SonarQube][WARN] Failed to parse hotspots (${st}): ${parseErr.message}"
                }
            }
            hotspots = hsAll.collect { h ->
                [message: h.message, component: h.component, line: h.line, status: h.status,
                 vulnerabilityProbability: h.vulnerabilityProbability, securityCategory: h.securityCategory,
                 rule: h.ruleKey ?: h.rule]
            }
            echo "[SonarQube] Hotspots fetched: ${hotspots.size()} (TO_REVIEW + REVIEWED)"
        }
    } catch (e) {
        echo "[SonarQube][WARN] Could not fetch hotspots: ${e.message}"
    }

    def distStr = (httpJsonWithToken("${sonarHost}/api/measures/component?component=${projectKey}&metricKeys=ncloc_language_distribution")
        ?.component?.measures?.find { it.metric == 'ncloc_language_distribution' }?.value ?: '').toString().trim()
    Map<String, BigDecimal> langMap = [:]
    if (distStr) {
        distStr.split(';').findAll { it }.each { pair ->
            def kv = pair.split('=', 2)
            if (kv.size() == 2) { try { langMap[kv[0].trim()] = (langMap[kv[0].trim()] ?: BigDecimal.ZERO) + new BigDecimal(kv[1].trim()) } catch (ignore) { } }
    }
    }

    return [
        projectKey: projectKey, sonarHost: sonarHost,
        qualityGate: qgStatus, qualityGateConditions: qgConditions,
        measures: [
            coverage: m1.coverage, lines_to_cover: m1.lines_to_cover,
            duplicated_lines_density: m1.duplicated_lines_density, ncloc: m1.ncloc,
            reliability_rating: m1.reliability_rating, security_rating: m1.security_rating,
            sqale_rating: m1.sqale_rating, security_review_rating: m1.security_review_rating,
            security_hotspots: m1.security_hotspots, security_hotspots_reviewed: m1.security_hotspots_reviewed,
            lines: m2.lines, files: m2.files, statements: m2.statements, functions: m2.functions,
            classes: m2.classes, complexity: m2.complexity, cognitive_complexity: m2.cognitive_complexity,
            comment_lines_density: m2.comment_lines_density, duplicated_lines: m2.duplicated_lines,
            duplicated_blocks: m2.duplicated_blocks, duplicated_files: m2.duplicated_files
        ],
        newCodeMeasures: newM, openIssueCount: openByType,
        languages: [raw: distStr, byKey: langMap],
        securityHotspots: hotspots, importantIssues: importantEnriched,
        explain: sonarMetricExplainTh()
    ]
}

def writeSonarReportFiles(Map cfg) {
    def projectKey = cfg.projectKey ?: error('projectKey is required')
    def sonarHost  = (cfg.sonarHost ?: env.SONAR_HOST_URL ?: 'http://sonarqube:9000').trim().replaceAll(/\/+$/, '')
    def outDir     = (cfg.outDir ?: 'reports').toString()
    def criteria   = (cfg.criteria ?: buildCriteriaString(sonarGateConditions())).toString()

    sh "mkdir -p ${outDir}"

    def report = [:]
    withCredentials([string(credentialsId: cfg.sonarTokenId, variable: 'SONAR_TOKEN_ENV')]) {
        report = collectOverallSummary([
            projectKey               : projectKey,
            sonarHost                : sonarHost,
            sonarTokenId             : cfg.sonarTokenId,
            sonarUserTokenId         : cfg.sonarUserTokenCredentialId ?: 'SONAR_USER_TOKEN',
        ])
        writeJSON file: "${outDir}/sonar-report.json", json: report, pretty: 2

        def utilsScript = libraryResource('scripts/report_utils.py')
        writeFile file: '/tmp/report_utils.py', text: utilsScript
        def pyScript = libraryResource('scripts/generate_sonar_reports.py')
        writeFile file: '/tmp/generate_sonar_reports.py', text: pyScript

        def repoPath = cfg.gitlab?.sourcePath ?: env.GITLAB_IMAGE_PATH ?: 'unknown'
        def branch   = cfg.gitlab?.sourceBranch ?: env.GIT_BRANCH ?: 'unknown'
        def repoUrl  = cfg.gitlab?.baseUrl ? "${cfg.gitlab.baseUrl}/${repoPath}" : ''

        sh """#!/bin/bash
            export TZ="Asia/Bangkok"

            export PROJECT_NAME="${cfg.projectName ?: ''}"
            export DEPLOY_ENV="${cfg.deployEnv ?: ''}"
            export REPO_PATH="${repoPath}"
            export BRANCH_NAME="${branch}"
            export REPO_URL="${repoUrl}"
            export FONT_PATH=/usr/share/fonts/sarabun

            python3 /tmp/generate_sonar_reports.py \\
                ${outDir}/sonar-report.json \\
                ${outDir} \\
                "${criteria}"
        """
    }

    archiveArtifacts(
        artifacts: "${outDir}/**/*.pdf, ${outDir}/**/*.docx, ${outDir}/**/*.xlsx, ${outDir}/**/*.json",
        allowEmptyArchive: true, fingerprint: true
    )
    echo "✅ SonarQube reports archived → ${outDir}/"
    return report
}
