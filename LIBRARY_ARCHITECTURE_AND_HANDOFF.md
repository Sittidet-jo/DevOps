# Jenkins Shared Library — Architecture และการถ่ายทอดความรู้ (ภาษาไทย)

เอกสารนี้เป็นแหล่งอ้างอิงหลักสำหรับการถ่ายทอดความรู้ (Knowledge Transfer) ของ Jenkins Shared Library สำหรับ DevSecOps ครอบคลุมสถาปัตยกรรม, ทุก stage ของ pipeline, ทุกไฟล์ source, และเหตุผลเบื้องหลังการออกแบบหลักๆ

---

## 1. System Architecture

### ภาพรวม Infrastructure

- **Jenkins** รันเป็น Docker container (custom image) บน Linux host ที่ provision ด้วย Ansible
- Docker image ของ Jenkins มีเครื่องมือที่จำเป็นทั้งหมด: Docker Buildx, Kustomize, ArgoCD CLI, Trivy, sonar-scanner, yq, semantic-release, pyenv + Python 3 พร้อม reportlab/python-docx/openpyxl สำหรับสร้างรายงาน PDF/DOCX/XLSX
- ใช้ **Docker-out-of-Docker**: Jenkins mount `/var/run/docker.sock` เข้าไปใน container
- Shared caches ถูก mount เป็น Docker named volumes: `trivy_cache`, `sonar_cache`, `npm_cache`, `yarn_cache`, `pip_cache`
- **ArgoCD** จัดการ Kubernetes deployments โดย watch manifest repository
- **GitLab** คือ source control และ Docker image registry
- **manifest repository** คือ GitLab repo แยกต่างหาก บน branch แยกต่อโปรเจกต์ (`${projectName}-manifest`) ซึ่งเก็บ Kustomize overlays
- **Discord Bot** และ **Discord Agent** คือ Python services แยกกัน ทำหน้าที่เป็น human-in-the-loop gates เชื่อม Jenkins input steps กับ Discord buttons

### โครงสร้าง Shared Library

```
vars/               Pipeline step functions — แต่ละไฟล์คือ DSL function ที่เรียกได้จาก Jenkinsfile
src/org/devops/     Shared Groovy classes — helpers และ config logic
resources/          K8s manifest templates (.tmpl) และ shell/Python scripts
scripts/            Python report generators + utility scripts
jcasc/              Jenkins Configuration as Code (Jinja2 template สำหรับ jenkins.yaml)
ansible/            Infrastructure roles และ playbooks
```

---

## 2. ขั้นตอน Pipeline End-to-End

ทุก stage กำหนดอยู่ใน `vars/generalPipeline.groovy` โดย entry point คือ `generalPipeline(cfg)` ที่ถูกเรียกจาก `Jenkinsfile` ของโปรเจกต์

### ตัวแปรระดับ Pipeline

```groovy
def scanGates   = [gitleaks: 'PASS', trivyFs: 'PASS']  // อัปเดตโดย runSecurityScans
def syncSkipped = false                                   // กำหนดเมื่อ autoSync gate ถูกข้ามหรือ timeout
def scanZipPath = null  // path ของ scan zip ที่สร้างที่ Quality Gate; ส่งไปยัง ciPostProcess
```

### Stage 1 — Setup & Checkout

ตรวจสอบว่า run แบบ manual หรือถูก trigger จาก GitLab push เรียก `ConfigParser.resolveRuntimeConfig(config, params)` เพื่อ resolve flags ทั้งหมดจาก YAML config + UI parameters Checkout source code เรียก `ciSetup(config)` เพื่อสร้าง `release.config.js` ตรวจสอบว่าไม่มีไฟล์ที่ track แล้วถูกแก้ไขโดย CI setup

### Stage 2 — Guard: Release-worthy Changes

สำหรับ non-manual runs เรียก `versioning.hasReleaseWorthyChanges()` ซึ่ง scan git log ตั้งแต่ tag ล่าสุดเพื่อหา conventional commits (`feat:`, `fix:`, `perf:`, `revert:`, breaking changes, `release: vX.Y.Z`) ยุติด้วย `NOT_BUILT` หากไม่พบ

### Stage 3 — Prepare Workspace For Test

รัน `prepareWorkspace(config)` ภายใน Docker image ที่เหมาะกับภาษา (node:X / python:X / golang:X จาก config) ติดตั้ง dependencies (`yarn install`, `npm install`, `pip install`, `go mod download`) ใช้ `--volumes-from` เพื่อ share persistent cache volumes

### Stage 4 — Unit Test

เรียก `prepareWorkspace.runTests(config)` ใน Docker context เดียวกัน ข้ามโดยอัตโนมัติหากไม่พบไฟล์ test Frontend รัน `jest --coverage`, Go รัน `go test ./...`, Python รัน `pytest --coverage`

### Stage 5 — Security & Quality Scan

เรียก `runSecurityScans(config)` ซึ่งรันเครื่องมือสามตัวพร้อมกัน:

- **Trivy FS**: สแกน filesystem ของโปรเจกต์เพื่อหา CVE ที่รู้จักใน dependencies; gate บน CRITICAL/HIGH counts ที่เกิน thresholds
- **Gitleaks**: ตรวจหา secrets ที่ commit แล้ว; gate บน finding ใดๆ (count > 0 = FAIL)
- **SonarQube**: static analysis; เรียก `createOrUpdateProject` (สร้าง quality gate conditions, กำหนด permissions, สร้าง/อัปเดต webhook), แล้ว `analyzeProject` ผ่าน `sonar-scanner`; รันเป็น background analysis

คืนค่า `[gitleaks: 'PASS'|'FAIL', trivyFs: 'PASS'|'FAIL']`

### Stage 6 — Quality Gate

เรียก `sonarqube.checkQualityGate(promptOnFail: false)` เพื่อรอผลจาก SonarQube webhook (timeout 20 นาที พร้อม API fallback) Gate layer เข้มงวด: open bugs หรือ vulnerabilities ใดๆ บังคับ `qgStatus = 'ERROR'` Archive รายงานสแกนทั้งหมด

รวมผล gate ทั้งหมด:

- **scan-only mode + ล้มเหลว**: mark UNSTABLE อัตโนมัติ (ไม่มี Discord prompt, ไม่มี user input)
- **โหมดอื่น + ล้มเหลว**:
  1. สร้าง zip รายงานทั้งหมดผ่าน `scripts/zip_scan_reports.sh`; เก็บ path ใน `scanZipPath`
  2. `notifier.sendScanGateToDiscord(...)` — ส่ง zip file เป็น attachment ไปยัง Discord webhook
  3. `notifier.sendScanGatePromptToBot(config, gateResults)` — HTTP POST ไปยัง `DISCORD_BOT_URL/send-scan-gate`; Discord bot แสดง embed พร้อมปุ่ม "Proceed (Unstable)" และ "Abort (Fail)"
  4. `input(id: 'QualityGate', ...)` — บล็อก pipeline ได้นาน 1 ชั่วโมง
  5. Proceed → mark UNSTABLE; Abort → FAILED

### Stage 7 — Create Release

เรียก `versioning.createRelease(...)` หาก `customVersion` ถูกระบุ จะตรวจสอบ semver format และสร้าง git tag หลังจาก confirmation prompt (ถ้าใหม่กว่า latest tag) มิฉะนั้น รัน `npx semantic-release` เพื่อ auto-bump version ตาม conventional commits

### Stage 8 — Setup Buildx

สร้าง `mybuilder` Docker Buildx builder ด้วย `docker-container` driver หากยังไม่มี

### Stage 9 — Build Docker Image

เรียก `myDocker.call(...)` ซึ่งรัน `docker buildx build --load` พร้อม registry-based layer caching (`--cache-from type=registry` / `--cache-to type=registry,mode=max`) อาจ inject ไฟล์ `.env.production` สำหรับ frontend builds จาก Jenkins secret file credential คืนค่า `dockerInfo` map พร้อม image tags

### Stage 10 — Resolve Image for Deploy

รันเฉพาะใน deploy-only modes (`!doBuild && (doDeploy || doCronOnly)`) ใช้ `params.customVersion` หากระบุ มิฉะนั้น resolve ผ่าน `git describe --tags --abbrev=0` สร้าง `gitlabRegistryImage` URL แบบเต็ม

### Stage 11 — Trivy Image Scan & SBOM

สแกน Docker image ที่ build ในเครื่อง (ไม่ใช่ remote registry image) เพื่อหา CVE สร้าง PDF/DOCX/XLSX reports ใน `reports/trivy/image/` นี่คือ FINAL security gate — ผล Trivy FS จะถูกแทนที่ด้วยผลนี้

Gate logic:
- FAIL และ pipeline เป็น UNSTABLE อยู่แล้ว: ข้ามต่อ (FS gate prompt แล้ว)
- FAIL และ pipeline ปกติ: `notifier.sendScanGatePromptToBot(config, [trivyImageFailed: true, inputId: 'TrivyImageGate'])` → bot embed → `input(id: 'TrivyImageGate', ...)` ไม่ส่ง zip ไปยัง Discord สำหรับ gate นี้

หลัง gate สร้าง SPDX และ CycloneDX SBOMs ผ่าน `sbom.call(...)`

### Stage 12 — Push Images

เรียก `myDocker.pushToGitlabRegistry(...)` เพื่อ tag และ push local image ไปยัง GitLab Container Registry ลบ local images หลัง push

### Stage 13 — Update Manifests

เรียก `updateManifests(config: config, dockerInfo: dockerInfo)` ซึ่งสร้าง `commonParams` จาก config และเรียก `kustomize.groovy` โดย `kustomize.groovy` จัดการ:

1. `Validation.applyDefaults(config)` — เติม defaults และเปิดใช้ scaler ที่ถูกต้อง (HPA/VPA/KEDA)
2. `GitOps.cloneAndCheckout(config)` — clone หรือ fetch manifest repo บน branch `${projectName}-manifest`
3. `BaseGenerator.ensureBase(config, rolloutEnabled)` — สร้าง `base/app/` และ `base/cronjob/` ใหม่จากไฟล์ `.tmpl`; สร้าง overlay skeleton directories หากยังไม่มี; commit และ push
4. `OverlayUpdater.updateOverlay(config, rolloutEnabled)` — สร้าง `patch-overrides.yaml` สำหรับ env เป้าหมาย; ตรวจสอบด้วย `kustomize build`; commit และ push
   - โหมด deploy-all: เรียกสองครั้ง (app แล้ว cronjob โดยใช้ `doCronOnly=true`)
   - โหมดเดี่ยว: เรียกครั้งเดียว

### Stage 14 — Create ArgoCD App & Sync

**เส้นทาง autoSync=Yes หรือ cron-only** (ปกติ): `argocd.call(...)` login ไปยัง ArgoCD, ลงทะเบียน manifest repo, สร้าง/อัปเดต app แต่ละตัวด้วย `argocd app create --upsert`, แล้ว sync และรอ

**เส้นทาง autoSync=No** (manual gate):
1. `argocd.call(skipSync: true)` — ลงทะเบียน apps ด้วย `--sync-policy none`; ไม่ sync
2. `notifier.sendSyncPromptToBot(config)` — HTTP POST ไปยัง `DISCORD_BOT_URL/send-sync-prompt` พร้อม zone_id, job, build, service, env, build_url; bot แสดง embed "Manual Sync Required" พร้อมปุ่ม Proceed/Skip
3. `timeout(30 MINUTES) { input(id: 'Sync', ...) }` — Jenkins บล็อก
4. **Proceed**: `argocd.syncApp(...)` ต่อ app → `argocd.getAppSyncStatus(...)` → `notifier.sendSyncResultToDiscord(result: 'proceed')` (green embed พร้อม sync status field)
5. **Skip**: `syncSkipped = true` → `sendSyncResultToDiscord(result: 'skip')` (gray embed)
6. **Timeout** (`ExceededTimeout`): `syncSkipped = true` → `sendSyncResultToDiscord(result: 'timeout')` (yellow embed)

### Stage 15 — DAST Scan & Canary Promotion

Guards: `dastScan == 'Yes' && deployStrategy == 'canary' && !doCronOnly && doDeploy && !syncSkipped`

รอนาน 10 นาทีให้ ArgoCD app กลายเป็น Healthy หรือ Suspended (canary หยุดที่ 0%) รัน OWASP ZAP: `zap-baseline.py` สำหรับ frontend, `zap-api-scan.py` (ถ้าพบ OpenAPI spec) สำหรับ backend ประเมิน HIGH/MEDIUM counts กับ thresholds

- PASS: `argocd.actionRollout(resume)` — canary ดำเนินผ่าน rollout steps
- FAIL: `argocd.actionRollout(abort)` + error — canary ถูก roll back

### Stage 16 — Auto-Promote Canary

Guards: `deployStrategy == 'canary' && dastScan != 'Yes' && !doCronOnly && doDeploy && !syncSkipped`

เมื่อไม่มี DAST แต่ canary strategy ทำงานอยู่: promote ผ่าน 0% ทันทีผ่าน `argocd.actionRollout(resume)`

### Stage 17 — Health Check & Notify

หาก `syncSkipped == true`: ออกก่อนกำหนด มิฉะนั้นเรียก `argocdHealthCheck(config, currentImageTag)`:
- App (`doDeploy`): `argocd app wait --health --timeout 300` — รอ pod health
- CronJob (`deployCronJobs` หรือ `doCronOnly`): `argocd app wait --sync --timeout 120` — batch workload ไม่มี running pod

### post: always — ciPostProcess

1. `archiveReports()` — archive ไฟล์รายงานทั้งหมด
2. `publishJUnit()` — publish JUnit XML test results
3. Scan zip: นำ `scanZipPath` กลับมาใช้ (ส่งจาก Quality Gate stage) หากกำหนดไว้แล้ว; มิฉะนั้นสร้าง zip ใหม่หาก `doScan`
4. `notifier.call(...)` — structured console log notification
5. `notifier.discordNotifier(...)` — Discord embed พร้อม optional scan zip attachment; embed title เปลี่ยนเป็น "DEPLOYMENT SKIPPED" เมื่อ `syncSkipped=true && status=SUCCESS`
6. `myDocker.cleanupBaseImage(dockerInfo)` — ลบ local Docker images
7. `cleanWs()` — ทำความสะอาด workspace สุดท้าย

---

## 3. Security Gate Discord Flow

### Quality Gate Flow (เมื่อ scan ล้มเหลวและ mode != scan-only)

```
Quality Gate stage (Stage 6)
  │
  ├─ zip รายงานสแกนทั้งหมด → scanZipPath
  │
  ├─ notifier.sendScanGateToDiscord(webhookCredentialId, ..., scanZipPath)
  │    POST ไปยัง Discord webhook ด้วย multipart form:
  │    payload_json = {"content": "Scan report — build #N"}
  │    file = @scan-reports-<project>-<env>-<build>.zip
  │    (ข้ามโดยไม่มีข้อผิดพลาดหากไม่มีไฟล์ zip)
  │
  ├─ notifier.sendScanGatePromptToBot(config, {gitleaksFailed, trivyFsFailed, sonarFailed, sonarGate})
  │    HTTP POST ไปยัง DISCORD_BOT_URL/send-scan-gate
  │    Header: X-Bot-Secret
  │    Bot แสดง embed พร้อม:
  │      Title: "Security Gate Failed — Decision Required"
  │      Fields: Zone, Job, Build, InputId (QualityGate), Service, Environment
  │              Gitleaks: PASS/FAIL, Trivy FS: PASS/FAIL, SonarQube: PASS/FAIL
  │              Jenkins: [Open Build](url)
  │      Buttons: "Proceed (Unstable)" / "Abort (Fail)"
  │      Timeout: 3600 วินาที (1 ชั่วโมง)
  │
  └─ input(id: 'QualityGate', message: UiHelper.gateMessage(...), ok: 'Proceed (Mark Unstable)')
       วิศวกรคลิกปุ่มบน Discord → bot เรียก agent → agent เรียก Jenkins Input API
       หรือวิศวกร reply /gate proceed | /gate abort ไปยัง embed
       หรือวิศวกรคลิก Proceed/Abort โดยตรงใน Jenkins UI
       Proceed → currentBuild.result = 'UNSTABLE'
       Abort → FlowInterruptedException → pipeline FAILED
```

### Trivy Image Gate (เมื่อ image scan ล้มเหลวและ pipeline ยังไม่เป็น UNSTABLE)

ไม่มีการส่ง zip ไปยัง Discord สำหรับ gate นี้ คาดว่าวิศวกรกำลัง watch Jenkins อยู่

```
Trivy Image Scan stage (Stage 11)
  │
  ├─ notifier.sendScanGatePromptToBot(config, {trivyImageFailed: true, inputId: 'TrivyImageGate'})
  │    HTTP POST ไปยัง DISCORD_BOT_URL/send-scan-gate
  │    Bot แสดง embed พร้อม:
  │      Title: "Trivy Image Scan FAILED (FINAL) — Decision Required"
  │      Field: Trivy Image: FAIL — vulnerabilities exceed threshold
  │      Buttons: "Proceed (Unstable)" / "Abort (Fail)"
  │
  └─ input(id: 'TrivyImageGate', ...)
       Proceed → currentBuild.result = 'UNSTABLE'
       Abort → pipeline FAILED
```

---

## 4. autoSync=No Gate — Discord Bot Flow แบบสมบูรณ์

```
Stage 14 — Create ArgoCD App & Sync (autoSync != 'Yes')
  │
  ├─ argocd.call(skipSync: true)
  │    ArgoCD app ถูกลงทะเบียนด้วย --sync-policy none
  │    Manifests อยู่ใน GitOps repo; Kubernetes state ไม่เปลี่ยนแปลง
  │
  ├─ notifier.sendSyncPromptToBot(config)
  │    HTTP POST ไปยัง DISCORD_BOT_URL/send-sync-prompt
  │    Header: X-Bot-Secret
  │    Payload: {zone_id, job, build, input_id: 'Sync', service, env, build_url}
  │    Bot แสดง embed "Manual Sync Required" พร้อมปุ่ม Proceed / Skip
  │    SyncView timeout: 1800 วินาที (30 นาที)
  │
  ├─ timeout(30 MINUTES) { input(id: 'Sync', ok: 'Proceed') }
  │
  ├─ [PROCEED] ผู้ใช้คลิก "Proceed" / reply /sync proceed
  │    Bot → call_agent → agent.py /input/{job}/{build}/Sync/proceed
  │    Agent → POST Jenkins .../proceedEmpty Basic Auth
  │    Jenkins ทำงานต่อ
  │    argocd.syncApp(appName, credId) → argocd app sync + wait --sync
  │    argocd.getAppSyncStatus(appName, credId) → parse JSON → "Synced" | "OutOfSync" | "Unknown"
  │    notifier.sendSyncResultToDiscord(result: 'proceed', argoSyncStatus)
  │      Sync Completed (สีเขียว) พร้อม ArgoCD Sync Status field
  │
  ├─ [SKIP] ผู้ใช้คลิก "Skip" / reply /sync skip
  │    Bot → call_agent → agent.py /input/{job}/{build}/Sync/abort
  │    syncSkipped = true
  │    notifier.sendSyncResultToDiscord(result: 'skip')
  │      Sync Skipped (สีเทา)
  │
  └─ [TIMEOUT] ไม่มีการตอบสนองภายใน 30 นาที
       SyncView.on_timeout: ปิด buttons, แก้ embed เป็น "TIMED OUT"
       Jenkins ดัก ExceededTimeout → timedOut = true
       syncSkipped = true
       notifier.sendSyncResultToDiscord(result: 'timeout')
         Sync Timed Out (สีเหลือง)
```

เมื่อ `syncSkipped == true`:
- DAST stage ถูกข้าม
- Auto-Promote Canary stage ถูกข้าม
- Health Check stage ออกก่อนกำหนด
- `discordNotifier` embed title เป็น "DEPLOYMENT SKIPPED" เมื่อ `status == SUCCESS`

---

## 5. รายละเอียดแต่ละไฟล์

### vars/ (Pipeline Step Functions)

**`generalPipeline.groovy`** — Pipeline entrypoint หลัก กำหนด stages ทั้งหมด, จัดการตัวแปร pipeline-scope `scanGates`, `syncSkipped`, และ `scanZipPath`, และประสาน calls ไปยัง step functions ทั้งหมด

**`ciSetup.groovy`** — สร้าง `release.config.js` สำหรับ semantic-release กำหนด branches, commit analyzer rules, changelog plugin รายการ assets ที่เฉพาะเจาะจงกับภาษาสำหรับ git plugin ตรวจสอบว่าไม่มีไฟล์ที่ track แล้วถูกแก้ไข

**`prepareWorkspace.groovy`** — ติดตั้ง project dependencies ภายใน Docker container ที่เหมาะกับภาษา (ใช้ร่วมกันผ่าน `--volumes-from`) `runTests()` ค้นหาและรัน unit tests สำหรับ frontend/Go/Python

**`runSecurityScans.groovy`** — รัน Trivy FS, Gitleaks, และ SonarQube พร้อมกัน เครื่องมือแต่ละตัวเขียน reports ไปยัง directory ของตัวเอง Deploy Python report scripts ไปยัง `/tmp` พร้อม `report_utils.py` ก่อนรัน คืนค่า gate results map

**`sonarqube.groovy`** — `createOrUpdateProject`: สร้าง project, quality gate, permissions, และ webhook (upsert ผ่าน `api/webhooks/list` + `api/webhooks/update`) `analyzeProject`: รัน `sonar-scanner` พร้อม arguments ที่เหมาะกับภาษา `checkQualityGate`: รอผล webhook, ใช้ strict bug/vuln override, สร้าง reports `collectOverallSummary`: ดึง metrics, issues, hotspots จาก SonarQube API

**`trivy.groovy`** — สแกน Docker image ที่ build แล้ว รัน `trivy image` พร้อม registry authentication สร้าง PDF/DOCX/XLSX ผ่าน Python script คืนค่า `'PASS'` หรือ `'FAIL'` ตาม CRITICAL/HIGH thresholds

**`dastScan.groovy`** — สแกนด้วย OWASP ZAP รอให้ ArgoCD app healthy กำหนด target URL จาก nodePort, service name, หรือ canary service รัน ZAP ใน Docker container (`ghcr.io/zaproxy/zaproxy:stable`) ประเมิน HIGH/MEDIUM risk counts คืนค่า gate result; throw บน FAIL เพื่อ trigger canary abort

**`versioning.groovy`** — `createRelease`: รัน semantic-release หรือสร้าง manual version tag `hasReleaseWorthyChanges`: ตรวจสอบ git log ตั้งแต่ tag ล่าสุดเพื่อหา commit types ที่ trigger release

**`myDocker.groovy`** — Build Docker image ด้วย BuildKit registry cache `pushToGitlabRegistry`: tag และ push ไปยัง GitLab Registry `cleanupBaseImage`: ลบ local images หลังใช้

**`kustomize.groovy`** — Entry point สำหรับการอัปเดต manifest เรียก Validation, GitOps, BaseGenerator, OverlayUpdater จัดการ deploy-all (OverlayUpdater สองครั้ง) และ single-mode (ครั้งเดียว)

**`updateManifests.groovy`** — ประกอบ `commonParams` จาก config และส่งไปยัง `kustomize.groovy` จัดการ defaults ของ canary/blue-green vs. standard strategy (replicas, resources, probes)

**`argocd.groovy`** — `call(...)`: login, ลงทะเบียน repo, `argocd app create --upsert`, sync และรอ (หรือข้าม) `syncApp(...)`: on-demand sync สำหรับ autoSync=No gate proceed path `actionRollout(...)`: resume/abort/retry Argo Rollouts `getAppSyncStatus(...)`: parse `.status.sync.status` จาก `argocd app get --output json` ผ่าน Python

**`argocdHealthCheck.groovy`** — รอให้แต่ละ ArgoCD app ถึง target state Apps: `--health --timeout 300` CronJobs: `--sync --timeout 120`

**`notifier.groovy`** — `call(...)`: structured console log notification `discordNotifier(...)`: Discord embed ผ่าน webhook `sendScanGateToDiscord(...)`: ส่ง scan zip เป็น webhook file attachment `sendScanGatePromptToBot(...)`: POST ไปยัง `/send-scan-gate` พร้อม gate result flags ทั้งหมด `sendSyncPromptToBot(...)`: POST ไปยัง `/send-sync-prompt` `sendSyncResultToDiscord(...)`: follow-up embed หลัง sync input resolve (green/gray/yellow)

**`ciPostProcess.groovy`** — จัดการ post-build cleanup Archive reports, publish JUnit, ใช้หรือสร้าง scan zip, เรียก `notifier.call` และ `notifier.discordNotifier`, ทำความสะอาด Docker images และ workspace

**`sbom.groovy`** — สร้าง SPDX และ CycloneDX SBOMs จาก built image โดยใช้ `trivy image --format spdx-json` และ `trivy image --format cyclonedx`

**`utils.groovy`** — `gitCheckout(...)`: ครอบ `git` step ด้วย sslVerify=false และ depth ที่กำหนดได้ `cleanupBaseImage(...)`: prune local Docker images `cleanupWorkspace(...)`: `cleanWs` พร้อม cache exclusions ที่กำหนดได้

### src/org/devops/ (Shared Classes)

**`ConfigParser.groovy`** — `resolveRuntimeConfig(cfg, params)`: resolve `deployEnv`, `forceRebuild`, `deployRegistry`, `deployStrategy`, `scalingStrategy`, `autoSync`, `kubeHealthCheck`, `analysis`, `dastScan`, `enableLogPvc`, `pipelineMode`, และ derived flags ทั้งหมด (`doScan`, `doBuild`, `doDeploy`, `doCronOnly`, `deployCronJobs`) `rolloutSpecFromConfig(cfg)`: สร้าง rollout spec `toSerializable(obj)`: แปลง config เป็น plain HashMap/ArrayList สำหรับ Jenkins CPS compatibility

**`CredentialConstants.groovy`** — Static final string constants สำหรับ Jenkins credential IDs ทั้งหมด: `GITLAB_PAT`, `GITLAB_DEPLOY`, `FRONTEND_ENV`, `ARGOCD`, `SONAR_TOKEN_ENV`

**`UiHelper.groovy`** — Static string constants สำหรับ Jenkins UI parameter descriptions `gateMessage(title, failedTools, hint)`: สร้าง multi-line input message ที่แสดงใน Jenkins UI

**`kustomize/BaseGenerator.groovy`** — `ensureBase(config, rolloutEnabled)`: ลบ `base/app/*.yaml` และ `base/cronjob/*.yaml`, เขียน resources ทั้งหมดจากไฟล์ `.tmpl`, สร้าง overlay skeleton directories สำหรับทุก env, commit และ push

**`kustomize/OverlayUpdater.groovy`** — `updateOverlay(config, rolloutEnabled)`: เลือก overlay directory ตาม `doCronOnly` flag, ลบ patches เก่า, กำหนด kustomize image/namesuffix/namespace, สร้าง `patch-overrides.yaml` (workload patch สำหรับ app; CronJob patch สำหรับ cron), รัน `kustomize build` เพื่อ validate, commit และ push

**`kustomize/GitOps.groovy`** — `cloneAndCheckout(config)`: clone manifest repo, checkout หรือสร้าง manifest branch

**`kustomize/RolloutHelper.groovy`** — `stepsBlock(config)`: render canary steps YAML block `canaryPatch(config)`: render Rollout strategy patch แบบเต็ม `kedaTriggersBlock(config)`: render KEDA trigger YAML `renderAnalysisStep(...)`: render analysis step พร้อม template args

**`kustomize/Utils.groovy`** — `tmpl(path, vars)`: โหลดไฟล์ `.tmpl` resource และแทนค่า `{{KEY}}` placeholders `gitCommitAndPush(branch, message)`: add, commit, และ push ด้วย retry+rebase logic (สูงสุด 10 ครั้ง)

**`kustomize/Validation.groovy`** — `applyDefaults(config)`: validate required fields, ใช้ scaling strategy (HPA/VPA/KEDA พร้อม env-based defaults), เติม port/image/namespace defaults, กำหนด scaler-specific fields `isRolloutEnabled(config)`: ตรวจสอบว่า rollout ถูก configure หรือไม่

---

## 6. โครงสร้าง Manifest Repository

```
manifest-repo/  (branch: <projectName>-manifest)
├── base/
│   ├── app/                              workload resources (สร้างโดย BaseGenerator)
│   │   ├── kustomization.yaml            รายการไฟล์ resource ทั้งหมด
│   │   ├── kustomize-config.yaml         name reference configuration
│   │   ├── deployment.yaml               standard rolling update (หรือ rollout.yaml สำหรับ canary)
│   │   ├── service.yaml                  (หรือ service-stable.yaml + service-canary.yaml สำหรับ canary)
│   │   ├── hpa.yaml / vpa.yaml / scaledobject.yaml   ตาม scalingStrategy
│   │   ├── analysis-template-newman.yaml Argo Rollouts Newman analysis
│   │   ├── analysis-template-prometheus.yaml Argo Rollouts Prometheus analysis
│   │   ├── rbac-analysis-job.yaml        RBAC สำหรับ analysis jobs
│   │   └── pvc-logs.yaml                 ถ้า enableLogPvc=Yes
│   └── cronjob/                          CronJob resources เท่านั้น (สร้างโดย BaseGenerator)
│       ├── kustomization.yaml
│       ├── cronjob-<project>-<name1>.yaml
│       └── cronjob-<project>-<name2>.yaml
└── overlays/
    ├── test/
    │   ├── app/                          ArgoCD app: <project>-app-test
    │   │   ├── kustomization.yaml        อ้างอิง: ../../../base/app
    │   │   └── patch-overrides.yaml      เขียนโดย OverlayUpdater; workload patch
    │   └── cronjob/                      ArgoCD app: <project>-cronjob-test
    │       ├── kustomization.yaml        อ้างอิง: ../../../base/cronjob
    │       └── patch-overrides.yaml      เขียนโดย OverlayUpdater; CronJob patch
    ├── dev/    (โครงสร้างเหมือน test/)
    ├── poc/    (โครงสร้างเหมือน test/)
    ├── uat/    (โครงสร้างเหมือน test/)
    └── prd/    (โครงสร้างเหมือน test/)
```

**กฎสำคัญ**: `base/app/` ไม่เคยมี CronJob resources `base/cronjob/` ไม่เคยมี Deployment/Rollout/Service resources `patch-overrides.yaml` ของแต่ละ overlay จะ patch เฉพาะ resources ที่อยู่ใน base ที่สอดคล้องกัน

---

## 7. ArgoCD App Naming

| App Type | ArgoCD App Name |
|----------|----------------|
| API/frontend workload | `${projectName}-app-${deployEnv}` |
| CronJob workload | `${projectName}-cronjob-${deployEnv}` |

ตัวอย่างสำหรับโปรเจกต์ `backend-api` ใน `prd`:
- `backend-api-app-prd`
- `backend-api-cronjob-prd`

Manifest repo branch เป็น `${projectName}-manifest` เสมอ ArgoCD app path คือ `overlays/${deployEnv}/app` หรือ `overlays/${deployEnv}/cronjob`

---

## 8. สถาปัตยกรรม Discord Bot

### bot.py (central bot)

- **Runtime**: asyncio รวม `discord.py` gateway client และ `aiohttp.web` HTTP server บน `:5000`
- **`zones.json`**: map `zone_id` → `{agent_url, description}` — หนึ่ง entry ต่อ Jenkins deployment zone
- **`SyncView`**: Discord UI button view สำหรับ autoSync=No gate Timeout: 1800 วินาที ปุ่ม: "Proceed" / "Skip" หลังคลิก: ปิด buttons, อัปเดต embed, เรียก `self.stop()` เพื่อยกเลิก timeout timer
- **`ScanGateView`**: Discord UI button view สำหรับ Quality Gate และ Trivy Image Gate Timeout: 3600 วินาที ปุ่ม: "Proceed (Unstable)" / "Abort (Fail)" หลังคลิก: ปิด buttons, อัปเดต embed, เรียก `self.stop()`
- **HTTP endpoint `/send-sync-prompt`** (POST): เรียกโดย `notifier.sendSyncPromptToBot` ตรวจสอบ `X-Bot-Secret` ค้นหา zone แสดง `SyncView` embed ไปยัง Discord channel ที่กำหนด
- **HTTP endpoint `/send-scan-gate`** (POST): เรียกโดย `notifier.sendScanGatePromptToBot` แสดง `ScanGateView` embed ตรวจสอบ `input_id == 'TrivyImageGate'` สำหรับ embed title/fields ที่แตกต่างกัน
- **`on_message`**: จัดการคำสั่ง `/sync proceed|skip` และ `/gate proceed|abort` แบบ text ต้องเป็น **reply** ไปยัง embed ที่สอดคล้อง ดึง zone/job/build/inputId จาก embed fields

### agent.py (per-zone sidecar)

- **Runtime**: FastAPI บน `:8000` (bind `127.0.0.1` โดย default)
- Deploy ควบคู่กับ Jenkins instance แต่ละตัว (หนึ่งตัวต่อ zone/cluster)
- **`POST /input/{job}/{build_number}/{input_id}/proceed`**: เรียก `POST Jenkins/.../proceedEmpty` ด้วย Basic Auth
- **`POST /input/{job}/{build_number}/{input_id}/abort`**: เรียก `POST Jenkins/.../abort` ด้วย Basic Auth
- **`GET /health`**: liveness probe
- ตรวจสอบ `X-Secret` header กับ `AGENT_SECRET` env var

### Call chain

```
Jenkins notifier.sendSyncPromptToBot / sendScanGatePromptToBot
  → HTTP POST bot:5000/send-sync-prompt | /send-scan-gate
    → Bot แสดง embed ไปยัง Discord channel
      → วิศวกรคลิกปุ่ม (หรือส่ง /sync | /gate text reply)
        → SyncView._act / ScanGateView._act / on_message
          → call_agent: POST agent_url/input/{job}/{build}/{inputId}/proceed|abort
            → Agent: POST Jenkins .../proceedEmpty|abort (Basic Auth)
              → Jenkins input() step ทำงานต่อหรือยุติ
```

---

## 9. เหตุผลการออกแบบโค้ด

**ทำไมต้องมี `patch-overrides.yaml` ไฟล์เดียวต่อ overlay?** Kustomize รองรับ `patches` list หลายรายการ แต่ไฟล์เดียวหลีกเลี่ยงปัญหา order dependency และทำให้ diff ใน manifest repo อ่านง่ายขึ้น

**ทำไมต้องแยก `base/app/` และ `base/cronjob/`?** CronJobs และ Deployments/Rollouts มีโครงสร้างต่างกันอย่างสิ้นเชิง การแยก base directories ป้องกันการปนเปื้อนข้ามกันในไฟล์ patch และทำให้ ArgoCD app แต่ละตัว track resources ขั้นต่ำที่จำเป็น

**ทำไม `OverlayUpdater` ต้องรัน `kustomize build . > rendered.yaml` ก่อน commit?** Fail-fast validation: หาก patch ผิดรูปแบบ error จะขึ้นใน Jenkins ก่อนที่ manifest ที่ผิดพลาดจะถึง ArgoCD หากไม่มีขั้นตอนนี้ ArgoCD จะ fail หลัง sync ซึ่งยากต่อการ debug

**ทำไม `Utils.substitute()` ใช้ `{{KEY}}` แทน Groovy GStrings ใน templates?** ไฟล์ `.tmpl` โหลดเป็น raw strings ผ่าน `libraryResource()` การใช้ explicit placeholder substitution ทำให้ format ของ template ไม่ขึ้นกับภาษา และหลีกเลี่ยง Groovy template compilation ภายใน CPS serialization boundary

**ทำไมต้องมี Discord tokens สองตัวแยกกัน (bot token + webhook URL)?** Bot token สำหรับ interactive gateway (ปุ่ม, text commands) Webhook URL สำหรับ one-way push notifications (scan zip attachment, sync result embeds) ทั้งสองมี permission model ที่แตกต่างกัน และ webhook ไม่ต้องการ bot instance ที่รันอยู่

**ทำไม `scanZipPath` ถึงเป็น pipeline-scope variable แทนที่จะส่งระหว่าง functions?** Jenkins pipeline variables ต้องข้ามขอบเขต CPS/Groovy serialization การส่งอย่างชัดเจนเป็น parameter ไปยัง `ciPostProcess` ทำให้ flow ชัดเจนและหลีกเลี่ยงปัญหา closure capture

**ทำไมต้องเรียก `self.stop()` หลังคลิกปุ่มใน `SyncView`/`ScanGateView`?** ถ้าไม่เรียก `self.stop()` จะมี `on_timeout` fire 30/60 นาทีต่อมาและเขียนทับ embed ที่แสดงผลการตัดสินใจของผู้ใช้แล้วด้วยข้อความ "TIMED OUT" การเรียก `self.stop()` ทันทีหลังคลิกปุ่มสำเร็จจะยกเลิก timeout task

---

## 10. วิธีการขยายระบบ

### เพิ่ม Scan Tool ใหม่

1. เพิ่ม parallel branch ใหม่ใน `vars/runSecurityScans.groovy`
2. เพิ่ม gate result key ของเครื่องมือใหม่ไปยัง returned map
3. ใน Quality Gate stage ของ `vars/generalPipeline.groovy` อ่าน key ใหม่และรวมใน `anyFailed`
4. เพิ่ม report files ของเครื่องมือใหม่ใน `archiveArtifacts` patterns ใน `vars/ciPostProcess.groovy`
5. หากเครื่องมือต้องการ Python report generator เพิ่ม script ใน `scripts/` และเรียกผ่าน `writeReportScripts()`

### เพิ่ม Pipeline Mode ใหม่

1. เพิ่ม mode string ไปยัง lists `SCAN_MODES`, `BUILD_MODES`, `DEPLOY_API_MODES`, หรือ `DEPLOY_CRONJOB_MODES` ใน `ConfigParser.groovy` ตามความเหมาะสม
2. เพิ่ม mode ไปยัง `choices` list ใน parameters block ของ `vars/generalPipeline.groovy`
3. อัปเดต `UiHelper.groovy` หาก description string ต้องการการอัปเดต
4. อัปเดต lists `DEPLOY_MODES`, `BUILD_MODES`, `SCAN_MODES` ใน `vars/notifier.groovy` ให้ตรงกัน
5. อัปเดต pipelineMode matrix ใน `CLAUDE.md` และ `Pipeline_flowchart.md`

### เพิ่ม Discord Notification Type ใหม่

1. เพิ่ม function ใหม่ใน `vars/notifier.groovy` (เช่น `sendNewEventToBot` หรือ `sendNewEventToDiscord`)
2. เพิ่ม HTTP endpoint ที่สอดคล้องใน `discord-jenkins-bot/bot/bot.py` พร้อม View class ใหม่หากต้องการปุ่ม
3. ลงทะเบียน endpoint ใหม่ใน `main()` ภายใต้ `app.router.add_post(...)`
4. เรียก notifier function จาก `vars/generalPipeline.groovy` ที่ stage ที่เหมาะสม
5. Document event ใหม่ใน Discord Notification Summary table

### เพิ่ม Kubernetes Resource Type ใหม่

1. สร้างไฟล์ `.tmpl` ใหม่ใน `resources/org/devops/kustomize/base/` โดยใช้ syntax `{{PLACEHOLDER}}`
2. อัปเดต `BaseGenerator.groovy` เพื่อ conditionally เพิ่ม filename ไปยัง `appResourceList` หรือ `cronResourceList`
3. เพิ่ม call `u.write(...)` เพื่อ render template พร้อม placeholder values ที่เหมาะสม
4. หาก resource ต้องการ overlay patch อัปเดต `OverlayUpdater.groovy`

### เพิ่ม Zone ใหม่ (Multi-Jenkins Deployment)

1. Deploy `agent/` instance ใหม่ที่ชี้ไปยัง Jenkins ใหม่
2. เพิ่ม entry ใน `discord-jenkins-bot/bot/zones.json`: `{"zone_id": "NewZone", "agent_url": "...", "description": "..."}`
3. Restart bot container
4. ใน project config YAML กำหนด `projectZoneName: 'NewZone'`

---

## 11. Anti-patterns ที่ต้องหลีกเลี่ยง

**ห้ามใช้ `env.X` สำหรับ pipeline config values** `config.X` คือค่าที่ resolve และ validate แล้ว `env.X` อาจ unset, stale, หรือถูก override โดย JCasC globals

**ห้าม add credentials แบบ inline** ต้องเพิ่มใน `CredentialConstants.groovy` เสมอและ reference ด้วยชื่อ constant

**ห้ามเขียน CronJob patches ไปยัง `base/app/` หรือ `overlays/<env>/app/`** CronJob resources อยู่เฉพาะใน `base/cronjob/` และ `overlays/<env>/cronjob/`

**ห้ามเรียก `argocd.actionRollout` โดยไม่ guard ด้วย `config.doDeploy && !syncSkipped`** หาก app ยังไม่ถูก deploy (cron-only mode หรือ sync ถูกข้าม) การเรียก actionRollout จะ fail พร้อม error ที่สับสน

**ห้ามเพิ่ม pipeline modes ใหม่โดยไม่อัปเดตไฟล์ทั้งสามพร้อมกัน** (`ConfigParser.groovy`, `generalPipeline.groovy`, `notifier.groovy`) mode lists ใน `notifier.groovy` ใช้ derive `didDeploy`/`didBuild`/`didScan` สำหรับ embed content และ suppress logic

**ห้ามใช้ Helm** โปรเจกต์นี้ใช้ Kustomize เท่านั้น Kustomize overlays ให้ per-env customization

**ห้ามเรียก `uploadToDefectDojo`** ถูกลบออกจาก `ciPostProcess` แล้ว

**ห้ามสร้างโหมด `full`** ใช้ `scan-build-deploy-all` แทน

**ห้ามข้าม `kustomize build` validation ก่อน commit** ขั้นตอน `kustomize build . > rendered.yaml` ใน `OverlayUpdater` คือ fail-fast guard การลบออกหมายความว่า patch ที่ผิดรูปแบบจะ break ArgoCD sync อย่างเงียบๆ

---

## 12. Semantic Release และรูปแบบ Commit

ส่วนนี้อธิบายระบบ versioning สำหรับสมาชิกทีมใหม่ — ทำความเข้าใจวิธีการทำงานและเหตุผลที่ออกแบบมาเช่นนี้

### ระบบทำงานอย่างไร

pipeline ใช้ **conventional commits** เป็นพื้นฐานในการตัดสินใจ version bump อัตโนมัติ แนวคิดหลักคือ: format ของ commit message กำหนดว่าจะ bump version หรือไม่ และ bump แบบไหน

เมื่อมี git push (ไม่ใช่ manual run) `Stage 2` จะเรียก `hasReleaseWorthyChanges()` ซึ่งดึง git log ตั้งแต่ tag ล่าสุดและตรวจสอบว่ามี commit ที่ตรงกับ pattern ที่กำหนดหรือไม่ หากไม่มีเลย pipeline หยุดทันทีด้วย `NOT_BUILT` ซึ่งช่วยประหยัด build time อย่างมากสำหรับ commits ที่เป็นแค่ docs หรือ maintenance

### ตาราง Commit Type ที่ trigger pipeline

| Commit prefix | Version bump | ตัวอย่าง | คำอธิบาย |
|---|---|---|---|
| `feat:` หรือ `feat(scope):` | minor (0.x.0) | `feat: add user login` | feature ใหม่ที่เพิ่มเข้ามา |
| `fix:` หรือ `fix(scope):` | patch (0.0.x) | `fix: resolve null pointer` | แก้ไข bug |
| `perf:` | patch (0.0.x) | `perf: optimize query` | ปรับปรุง performance |
| `revert:` | patch (0.0.x) | `revert: revert feat: add login` | ย้อนกลับ commit ก่อนหน้า |
| `feat!:` / `fix!:` / `type(scope)!:` | major (x.0.0) | `feat!: remove legacy API` | Breaking change — ! หลัง type |
| `BREAKING CHANGE:` ใน body | major (x.0.0) | ใน commit body | Breaking change ใน body ของ commit |
| `release: vX.Y.Z` | (manual marker) | `release: v1.2.3` | สำหรับ manual tag push |

### ตาราง Commit Type ที่ไม่ trigger pipeline

| Commit prefix | ความหมาย | เหตุผลที่ไม่ trigger |
|---|---|---|
| `docs:` | อัปเดต documentation | ไม่มีการเปลี่ยนแปลง code จริง |
| `chore:` | งาน maintenance ทั่วไป | ไม่กระทบ functionality |
| `style:` | แก้ไข formatting/whitespace | ไม่กระทบ logic |
| `test:` | เพิ่มหรือแก้ test | ไม่กระทบ production code |
| `refactor:` | restructure โค้ดโดยไม่เปลี่ยน behavior | ไม่มี feature ใหม่หรือ bug fix |
| `ci:` | เปลี่ยนแปลง CI/CD config | ไม่กระทบ application |
| `build:` | เปลี่ยนแปลง build system | ไม่กระทบ application |
| `[skip ci]` ใน message | ข้าม CI โดยตรง | explicit skip |

### เส้นทาง 1: customVersion ถูกระบุ (manual version)

เส้นทางนี้ใช้เมื่อวิศวกรต้องการกำหนด version เองแทนที่จะให้ semantic-release คำนวณ:

```
customVersion = "2.1.0" ถูก pass ใน Jenkins parameters
  │
  ├─ ตรวจสอบ semver format (x.y.z หรือ x.y.z-suffix)
  │    └─ ผิด format → error ทันที
  │
  ├─ tag "v2.1.0" มีอยู่แล้ว?
  │    └─ ใช่ → นำกลับมาใช้ทันที (ไม่สร้าง tag ใหม่) → รัน build
  │
  ├─ "2.1.0" เก่ากว่า latest tag?
  │    └─ ใช่ → build image เท่านั้น ไม่สร้าง tag → เหมาะสำหรับ hotfix บน version เก่า
  │
  ├─ "2.1.0" ใหม่กว่าหรือเท่ากับ latest tag?
  │    └─ แสดง Jenkins input() prompt ยืนยัน (timeout 5 นาที)
  │         "⚠️ About to create Git Tag v2.1.0"
  │         "Current Latest Tag: v2.0.3"
  │         ยืนยัน → สร้าง annotated git tag + push
  │         ยกเลิก/timeout → ABORTED
  │
  └─ ทำงานต่อด้วย version "2.1.0"
```

### เส้นทาง 2: auto mode (semantic-release)

เส้นทางนี้ใช้โดย default เมื่อไม่มี customVersion:

```
ไม่มี customVersion
  │
  ├─ รัน npx semantic-release --ci --branch $BRANCH_NAME
  │    │
  │    ├─ วิเคราะห์ commits ตั้งแต่ tag ล่าสุด
  │    ├─ feat: → bump minor
  │    ├─ fix:/perf:/revert: → bump patch
  │    ├─ BREAKING CHANGE → bump major
  │    └─ อัปเดต CHANGELOG, สร้าง tag, push
  │
  ├─ อ่าน tag ใหม่จาก git describe --tags --abbrev=0
  │
  └─ คืนค่า version string
       ถ้าไม่พบ tag → default "0.0.0"
```

### ตัวอย่าง commit messages พร้อมผลลัพธ์

```
# trigger pipeline — version bump
feat: เพิ่มระบบ login                    → minor bump (1.1.0 → 1.2.0)
feat(auth): เพิ่ม OAuth2 support         → minor bump พร้อม scope
fix: แก้ null pointer ใน user service    → patch bump (1.1.0 → 1.1.1)
fix(api): แก้ response format ผิด        → patch bump พร้อม scope
perf: optimize database query            → patch bump
revert: revert feat: add login           → patch bump (ย้อนกลับ feature)
feat!: เปลี่ยน API response format        → MAJOR bump (1.x.x → 2.0.0)
fix!: ลบ deprecated endpoint             → MAJOR bump (breaking)

# commit body มี BREAKING CHANGE
feat: refactor authentication system

BREAKING CHANGE: JWT token format เปลี่ยนจาก HS256 เป็น RS256
                 client ทั้งหมดต้องอัปเดต token validation

# ไม่ trigger pipeline
docs: update API documentation           → NOT_BUILT (ข้าม)
chore: update npm dependencies           → NOT_BUILT (ข้าม)
style: fix code formatting               → NOT_BUILT (ข้าม)
test: add unit tests for auth module     → NOT_BUILT (ข้าม)
refactor: extract helper functions       → NOT_BUILT (ข้าม)
ci: update github actions workflow       → NOT_BUILT (ข้าม)
```

### Guard Stage Flow — แผนผัง

```
Git Push เกิดขึ้น → Stage 2 เริ่มทำงาน
  │
  ├─ config.isManualRun == true?
  │    └─ ใช่ → ข้าม guard ทั้งหมด → ไปขั้นตอนถัดไป
  │
  └─ ไม่ใช่ → เรียก versioning.hasReleaseWorthyChanges()
       │
       ├─ ดึง git log ตั้งแต่ last tag:
       │    git log --format='%s%n%b' ${lastTag}..HEAD
       │    └─ ไม่มี tag เลยในโปรเจกต์ → ถือว่า release-worthy → pipeline รัน
       │
       ├─ เขียน commits ลงไฟล์ commits_since_last_tag.txt
       │
       ├─ ตรวจสอบด้วย grep patterns:
       │    Pattern 1: ^(feat|fix|perf|revert)(\([^)]+\))?(!)?:
       │    Pattern 2: ^([a-z]+)(\([^)]+\))?!:
       │    Pattern 3: ^BREAKING CHANGE(S)?:
       │    Pattern 4: (^|[[:space:]])release:[[:space:]]v?[0-9]+\.[0-9]+\.[0-9]+
       │
       ├─ พบ pattern ใดๆ → hasReleaseWorthyChanges = true → pipeline ทำงานต่อ
       └─ ไม่พบเลย → currentBuild.result = 'NOT_BUILT' → pipeline หยุด
```

### ทำไมต้องออกแบบเช่นนี้?

การใช้ conventional commits และ semantic-release ช่วยให้:
1. **ไม่มี human error** ในการกำหนด version — version bump อัตโนมัติตาม commit type
2. **ประหยัด CI resources** — commits ที่ไม่มี production impact ไม่รัน build/scan/deploy
3. **CHANGELOG อัตโนมัติ** — semantic-release สร้าง CHANGELOG จาก commit messages
4. **ความชัดเจน** — ทีมเข้าใจทันทีว่า commit นี้ impact อะไรจาก prefix

