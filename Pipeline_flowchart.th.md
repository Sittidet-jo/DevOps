# แผนผัง Jenkins Pipeline (ภาษาไทย)

## ภาพรวมขั้นตอนการทำงาน

แผนผังด้านล่างแสดงขั้นตอนการทำงานทั้งหมดของ pipeline ตั้งแต่ต้นจนจบ node labels และ edge labels ทั้งหมดเป็นภาษาอังกฤษตามที่กำหนดใน `vars/generalPipeline.groovy`

```mermaid
flowchart TD
    START([Pipeline Triggered]) --> SETUP

    SETUP["**Setup & Checkout**\ncleanWs · resolveRuntimeConfig\ngitCheckout · ciSetup\nscanZipPath = null"]
    SETUP --> GUARD

    GUARD{"Manual Run?"}
    GUARD -->|Yes — skip guard| SCAN_CHECK
    GUARD -->|No| WORTHY{"Release-worthy\nChanges?"}
    WORTHY -->|No| SKIP([NOT_BUILT])
    WORTHY -->|Yes| SCAN_CHECK

    SCAN_CHECK{"doScan?"}
    SCAN_CHECK -->|No| BUILD_CHECK
    SCAN_CHECK -->|Yes| PREP

    PREP["**Prepare Workspace**\ninstall deps in Docker container\n(node / python / go)"]
    PREP --> TEST["**Unit Test**\nprepareWorkspace.runTests\nskip if no test files"]
    TEST --> SCAN["**Security & Quality Scan**\nGitleaks · Trivy FS · SonarQube\n(parallel)"]
    SCAN --> GATE{"All gates\nPassed?"}
    GATE -->|All pass| BUILD_CHECK
    GATE -->|Fail + scan-only| UNSTABLE_SCAN[/"Mark UNSTABLE\nauto, no prompt"/]
    GATE -->|Fail + other mode| ZIP_REPORTS

    ZIP_REPORTS["zip scan reports\nscanZipPath = zip filename\nnotifier.sendScanGateToDiscord\n(zip attachment to webhook)"]
    ZIP_REPORTS --> BOT_SCAN_GATE["notifier.sendScanGatePromptToBot\nHTTP POST DISCORD_BOT_URL/send-scan-gate\ninputId: QualityGate\nBot posts ScanGateView embed\n(Proceed Unstable / Abort Fail)"]
    BOT_SCAN_GATE --> INPUT_QUALITY{{"Jenkins input\nid: QualityGate\ntimeout: 1 HOUR"}}
    INPUT_QUALITY -->|Proceed| UNSTABLE_SCAN
    INPUT_QUALITY -->|Abort| FAIL([FAILED])
    UNSTABLE_SCAN --> BUILD_CHECK

    BUILD_CHECK{"doBuild?"}
    BUILD_CHECK -->|No| RESOLVE_CHECK
    BUILD_CHECK -->|Yes| RELEASE

    RELEASE["**Create Release**\nversioning.createRelease\nsemantic-release or custom tag"]
    RELEASE -->|No release-worthy changes| SKIP
    RELEASE -->|Got version| BUILDX

    BUILDX["**Setup Buildx**\ndocker buildx inspect or create mybuilder"]
    BUILDX --> BUILD["**Build Docker Image**\nmyDocker.call\nbuildx --load\ncache-from/to registry"]
    BUILD --> TRIVY_CHECK

    TRIVY_CHECK{"doBuild\n&& doScan?"}
    TRIVY_CHECK -->|Yes| TRIVY["**Trivy Image Scan & SBOM**\ntrivy image (FINAL gate)\nsbom SPDX + CycloneDX"]
    TRIVY --> TRIVY_GATE{"Image Gate?"}
    TRIVY_GATE -->|Pass| PUSH
    TRIVY_GATE -->|Fail + already UNSTABLE| PUSH
    TRIVY_GATE -->|Fail + fresh| BOT_IMG_GATE["notifier.sendScanGatePromptToBot\ntrivyImageFailed=true\ninputId: TrivyImageGate\n(no zip sent)"]
    BOT_IMG_GATE --> INPUT_IMG{{"Jenkins input\nid: TrivyImageGate"}}
    INPUT_IMG -->|Proceed| UNSTABLE_IMG[/"Mark UNSTABLE"/]
    INPUT_IMG -->|Abort| FAIL
    UNSTABLE_IMG --> PUSH
    TRIVY_CHECK -->|No| PUSH

    PUSH["**Push Images**\nmyDocker.pushToGitlabRegistry"]
    PUSH --> DEPLOY_CHECK

    RESOLVE_CHECK{"!doBuild &&\n(doDeploy || doCronOnly)?"}
    RESOLVE_CHECK -->|No| HEALTH
    RESOLVE_CHECK -->|Yes| RESOLVE["**Resolve Image for Deploy**\ncustomVersion or git describe --tags"]
    RESOLVE --> DEPLOY_CHECK

    DEPLOY_CHECK{"doDeploy\nor doCronOnly?"}
    DEPLOY_CHECK -->|No| HEALTH
    DEPLOY_CHECK -->|Yes| MANIFEST

    MANIFEST["**Update Manifests**\nkustomize.groovy\nBaseGenerator · OverlayUpdater x N\ngit commit + push manifest-repo"]
    MANIFEST --> AUTOSYNC_CHECK

    AUTOSYNC_CHECK{"autoSync != Yes\n&& doDeploy?"}
    AUTOSYNC_CHECK -->|No — autoSync=Yes or cronOnly| ARGOCD_NORMAL
    AUTOSYNC_CHECK -->|Yes — manual gate| ARGOCD_REGISTER

    ARGOCD_NORMAL["**ArgoCD Normal Sync**\nargocd app create --upsert\nargocd app sync + wait"]
    ARGOCD_NORMAL --> DAST_CHECK

    ARGOCD_REGISTER["**ArgoCD Register Only**\nargocd app create --upsert\nskipSync=true"]
    ARGOCD_REGISTER --> BOT_SYNC["notifier.sendSyncPromptToBot\nHTTP POST DISCORD_BOT_URL/send-sync-prompt\nBot posts SyncView embed (Proceed / Skip)"]
    BOT_SYNC --> INPUT_SYNC{{"Jenkins input\nid: Sync\ntimeout: 30 MINUTES"}}
    INPUT_SYNC -->|Proceed| SYNC_APP
    INPUT_SYNC -->|Skip| SYNC_SKIP
    INPUT_SYNC -->|Timeout| SYNC_TIMEOUT

    SYNC_APP["argocd.syncApp\nargocd.getAppSyncStatus"]
    SYNC_APP --> DISCORD_PROCEED["sendSyncResultToDiscord\nresult=proceed\nSync Completed (green)"]
    DISCORD_PROCEED --> DAST_CHECK

    SYNC_SKIP["syncSkipped = true"]
    SYNC_SKIP --> DISCORD_SKIP["sendSyncResultToDiscord\nresult=skip\nSync Skipped (gray)"]
    DISCORD_SKIP --> DAST_CHECK

    SYNC_TIMEOUT["syncSkipped = true"]
    SYNC_TIMEOUT --> DISCORD_TIMEOUT["sendSyncResultToDiscord\nresult=timeout\nSync Timed Out (yellow)"]
    DISCORD_TIMEOUT --> DAST_CHECK

    DAST_CHECK{"dastScan==Yes\n&& canary\n&& doDeploy\n&& !doCronOnly\n&& !syncSkipped?"}
    DAST_CHECK -->|No| AUTOPROMOTE_CHECK
    DAST_CHECK -->|Yes| DAST["**DAST Scan & Canary Promotion**\nWait ArgoCD healthy (canary paused at 0%)\nOWASP ZAP scan"]
    DAST --> DAST_GATE{"DAST Gate?"}
    DAST_GATE -->|Pass| RESUME["argocd.actionRollout resume\npromote past 0%"]
    DAST_GATE -->|Fail| ABORT_CANARY["argocd.actionRollout abort\nFAILED"]
    RESUME --> HEALTH

    AUTOPROMOTE_CHECK{"canary\n&& dastScan!=Yes\n&& doDeploy\n&& !doCronOnly\n&& !syncSkipped?"}
    AUTOPROMOTE_CHECK -->|No| HEALTH
    AUTOPROMOTE_CHECK -->|Yes| AUTO_PROMOTE["**Auto-Promote Canary**\nargocd.actionRollout resume\n(no DAST — promote immediately)"]
    AUTO_PROMOTE --> HEALTH

    HEALTH["**Health Check & Notify**\nif syncSkipped → return early\nelse argocdHealthCheck\n  app → wait --health 300s\n  cronjob → wait --sync 120s"]
    HEALTH --> POST

    POST["**post: always — ciPostProcess**\narchiveArtifacts · publishJUnit\nreuse scanZipPath or create zip\nnotifier.call (console)\nnotifier.discordNotifier (embed + zip)\ncleanupDocker · cleanWs"]
    POST --> END([Done])
```

---

## แผนผัง Quality Gate Discord Flow

แผนผังด้านล่างแสดงขั้นตอนที่เกิดขึ้นเมื่อ scan ล้มเหลวและ mode ไม่ใช่ `scan-only` โดยมีการส่ง zip รายงาน และให้วิศวกรตัดสินใจผ่าน Discord

```mermaid
flowchart TD
    SCAN_FAIL(["Any scan gate failed\nand mode != scan-only"]) --> ZIP

    ZIP["zip scan reports\nscripts/zip_scan_reports.sh\nscanZipPath = zip filename"]
    ZIP --> WEBHOOK

    WEBHOOK["notifier.sendScanGateToDiscord\nPOST to Discord webhook\nmultipart form:\n  payload_json = caption\n  file = @scan-zip\n(skips if no zip exists)"]
    WEBHOOK --> BOT_POST

    BOT_POST["notifier.sendScanGatePromptToBot\nHTTP POST DISCORD_BOT_URL/send-scan-gate\nHeader: X-Bot-Secret\nBody: {zone_id, job, build,\n  input_id: 'QualityGate',\n  service, env, build_url,\n  gitleaks_pass, trivy_fs_pass,\n  sonar_pass, sonar_gate}"]
    BOT_POST --> BOT_RECV

    BOT_RECV["bot.py: handle_send_scan_gate\nLookup zone_id in zones.json\nBuild embed with scan field results\nPost ScanGateView to Discord channel"]
    BOT_RECV --> EMBED

    EMBED{{"Discord ScanGateView Embed\nProceed (Unstable) / Abort (Fail)\n1-hour window"}}

    EMBED -->|"Button: Proceed (Unstable)\nor /gate proceed"| BOT_PROCEED
    EMBED -->|"Button: Abort (Fail)\nor /gate abort"| BOT_ABORT
    EMBED -->|"1 hour elapsed — on_timeout"| TIMEOUT_GATE

    BOT_PROCEED["ScanGateView._act(proceed)\ncall_agent → POST agent/input/.../QualityGate/proceed\nAgent → POST Jenkins .../proceedEmpty\nEmbed updated: GATE BYPASSED (orange)"]
    BOT_PROCEED --> JENKINS_PROCEED["Jenkins input() resumes\ncurrentBuild.result = UNSTABLE"]

    BOT_ABORT["ScanGateView._act(abort)\ncall_agent → POST agent/input/.../QualityGate/abort\nAgent → POST Jenkins .../abort\nEmbed updated: GATE ABORTED (red)"]
    BOT_ABORT --> JENKINS_ABORT["Jenkins FlowInterruptedException\nPipeline FAILED"]

    TIMEOUT_GATE["ScanGateView.on_timeout\nDisable buttons\nEmbed: GATE TIMED OUT (dark grey)\n(Jenkins aborts on timeout)"]
    TIMEOUT_GATE --> JENKINS_ABORT

    JENKINS_PROCEED --> CONTINUE(["Pipeline continues\n(UNSTABLE)"])
```

---

## รายละเอียด autoSync=No Gate

แผนผังด้านล่างแสดงขั้นตอนการ sync แบบ manual ผ่าน Discord เมื่อ `autoSync != 'Yes'` และ `doDeploy == true`

```mermaid
flowchart TD
    ENTER(["Stage 14: Create ArgoCD App & Sync\nautoSync != Yes && doDeploy"]) --> REG

    REG["argocd.call skipSync=true\nRegister app(s) — sync-policy none\nManifests staged; K8s UNCHANGED"]
    REG --> POST_BOT

    POST_BOT["notifier.sendSyncPromptToBot\nHTTP POST DISCORD_BOT_URL/send-sync-prompt\nHeader: X-Bot-Secret\nPayload: {zone_id, job, build,\n  input_id: Sync, service, env, build_url}"]
    POST_BOT --> BOT_RECV

    BOT_RECV["bot.py: handle_send_sync_prompt\nLookup zone_id in zones.json\nPost SyncView embed to Discord channel\n30-minute window"]
    BOT_RECV --> EMBED

    EMBED{{"Discord SyncView Embed\nProceed / Skip\n30-minute window"}}

    EMBED -->|"Button: Proceed\nor /sync proceed"| BOT_PROCEED
    EMBED -->|"Button: Skip\nor /sync skip"| BOT_SKIP
    EMBED -->|"30 min elapsed\non_timeout"| BOT_TIMEOUT

    BOT_PROCEED["call_agent proceed\nPOST agent/input/{job}/{build}/Sync/proceed\nAgent → Jenkins .../proceedEmpty\nEmbed: SYNCED (green)"]
    BOT_PROCEED --> JENKINS_PROCEED

    BOT_SKIP["call_agent abort\nPOST agent/input/{job}/{build}/Sync/abort\nAgent → Jenkins .../abort\nEmbed: SKIPPED (gray)"]
    BOT_SKIP --> JENKINS_SKIP

    BOT_TIMEOUT["on_timeout fires\nDisable buttons\nEmbed: TIMED OUT (dark grey)"]
    BOT_TIMEOUT --> JENKINS_TIMEOUT

    JENKINS_PROCEED["Jenkins input resumes\nargocd.syncApp per app\nargocd.getAppSyncStatus\n→ Synced / OutOfSync / Unknown"]
    JENKINS_PROCEED --> DISCORD_GREEN["sendSyncResultToDiscord result=proceed\nSync Completed (green)\n+ ArgoCD Sync Status field"]
    DISCORD_GREEN --> DONE

    JENKINS_SKIP["FlowInterruptedException\n(cause != ExceededTimeout)\nsyncSkipped = true"]
    JENKINS_SKIP --> DISCORD_GRAY["sendSyncResultToDiscord result=skip\nSync Skipped (gray)"]
    DISCORD_GRAY --> DONE

    JENKINS_TIMEOUT["FlowInterruptedException\n(cause == ExceededTimeout)\nsyncSkipped = true"]
    JENKINS_TIMEOUT --> DISCORD_YELLOW["sendSyncResultToDiscord result=timeout\nSync Timed Out (yellow)"]
    DISCORD_YELLOW --> DONE

    DONE(["Continue → DAST / Health Check\nsyncSkipped=true → skip DAST + health"])
```

---

## ตาราง Pipeline Mode Matrix

ตารางด้านล่างสรุป flags ที่ถูก set สำหรับแต่ละ pipeline mode มาจาก `ConfigParser.groovy`

| โหมด | doScan | doBuild | doDeploy (app) | deployCronJobs | doCronOnly |
|---|:---:|:---:|:---:|:---:|:---:|
| `scan-only` | yes | | | | |
| `scan-build` | yes | yes | | | |
| `scan-build-deploy-all` | yes | yes | yes | Yes | |
| `scan-build-deploy-app` | yes | yes | yes | | |
| `scan-build-deploy-cronjob` | yes | yes | | Yes | yes |
| `build-only` | | yes | | | |
| `build-deploy-all` | | yes | yes | Yes | |
| `build-deploy-app` | | yes | yes | | |
| `build-deploy-cronjob` | | yes | | Yes | yes |
| `deploy-all` | | | yes | Yes | |
| `deploy-app` | | | yes | | |
| `deploy-cronjob` | | | | Yes | yes |

> `deployCronJobs` ถูกคำนวณอัตโนมัติจาก mode — ไม่ใช่ UI parameter
> `doCronOnly` = อยู่ใน DEPLOY_CRONJOB_MODES และ**ไม่**อยู่ใน DEPLOY_API_MODES
> โหมด config เริ่มต้น (เมื่อไม่มี param override): `build-deploy-all` ไม่มีโหมด `full`

---

## แผนผัง Manifest Update Flow (kustomize.groovy)

แผนผังด้านล่างแสดงขั้นตอนการอัปเดต Kubernetes manifests ผ่าน Kustomize

```mermaid
flowchart TD
    START([kustomize.call]) --> VALIDATION
    VALIDATION["Validation.applyDefaults\nresolve HPA/VPA/KEDA strategy\nports · secrets · defaults"]
    VALIDATION --> GITOPS["GitOps.cloneAndCheckout\nclone or fetch manifest-repo\ncheckout projectName-manifest branch"]
    GITOPS --> BASE["BaseGenerator.ensureBase\nrm base/app/*.yaml base/cronjob/*.yaml\nwrite all resources from .tmpl files\ncreate overlay skeletons (if missing)\ngit commit + push"]
    BASE --> MODE_CHECK

    MODE_CHECK{"deployApp && deployCron?\n(doDeploy && deployCronJobs==Yes)"}
    MODE_CHECK -->|"Yes — deploy-all modes\n2 updateOverlay calls"| APP_OVL
    MODE_CHECK -->|"No — single mode\n1 updateOverlay call"| SINGLE

    APP_OVL["OverlayUpdater.updateOverlay\ndoCronOnly=false\noverlays/env/app/\npatch-overrides.yaml (workload)"]
    APP_OVL --> CRON_OVL["OverlayUpdater.updateOverlay\ndoCronOnly=true\noverlays/env/cronjob/\npatch-overrides.yaml (CronJob)"]
    CRON_OVL --> DONE([Done])

    SINGLE["OverlayUpdater.updateOverlay\npath: doCronOnly=false → app/\n       doCronOnly=true  → cronjob/"]
    SINGLE --> DONE
```

---

## โครงสร้าง Manifest Repository

```
manifest-repo/   (branch: <projectName>-manifest)
├── base/
│   ├── app/                          workload resources (Deployment หรือ Rollout + Service + scalers)
│   │   ├── kustomization.yaml        รายการไฟล์ resource
│   │   ├── kustomize-config.yaml     name reference config
│   │   ├── deployment.yaml           standard rolling update
│   │   │   (หรือ rollout.yaml)       canary path
│   │   ├── service.yaml              (หรือ service-stable.yaml + service-canary.yaml)
│   │   ├── hpa.yaml / vpa.yaml / scaledobject.yaml
│   │   ├── analysis-template-newman.yaml
│   │   ├── analysis-template-prometheus.yaml
│   │   ├── rbac-analysis-job.yaml
│   │   └── pvc-logs.yaml             ถ้า enableLogPvc=Yes
│   └── cronjob/                      CronJob resources เท่านั้น
│       ├── kustomization.yaml
│       ├── cronjob-<project>-<name1>.yaml
│       └── cronjob-<project>-<name2>.yaml
└── overlays/
    ├── test/
    │   ├── app/                       ArgoCD: <project>-app-test
    │   │   ├── kustomization.yaml     → ../../../base/app
    │   │   └── patch-overrides.yaml   เขียนโดย OverlayUpdater
    │   └── cronjob/                   ArgoCD: <project>-cronjob-test
    │       ├── kustomization.yaml     → ../../../base/cronjob
    │       └── patch-overrides.yaml   เขียนโดย OverlayUpdater
    ├── dev/  (โครงสร้างเหมือนกัน)
    ├── poc/  (โครงสร้างเหมือนกัน)
    ├── uat/  (โครงสร้างเหมือนกัน)
    └── prd/  (โครงสร้างเหมือนกัน)
```

---

## ArgoCD Apps ต่อ Mode

| โหมด | ArgoCD apps ที่ลงทะเบียนและ sync |
|---|---|
| `scan-build-deploy-all` / `build-deploy-all` / `deploy-all` | `<project>-app-<env>` + `<project>-cronjob-<env>` |
| `scan-build-deploy-app` / `build-deploy-app` / `deploy-app` | `<project>-app-<env>` เท่านั้น |
| `scan-build-deploy-cronjob` / `build-deploy-cronjob` / `deploy-cronjob` | `<project>-cronjob-<env>` เท่านั้น |

> autoSync=No gate ใช้ได้เฉพาะเมื่อ `doDeploy=true` (app path)
> โหมด `doCronOnly=true` จะ sync ทันทีเสมอ (ไม่มี manual gate)

---

## กลยุทธ์ Health Check

| ArgoCD App | เงื่อนไข `argocd app wait` | Timeout | เหตุผล |
|---|---|---|---|
| `<project>-app-<env>` | `--health` | 300s | Running pod — ต้องรอ pod ให้ healthy |
| `<project>-cronjob-<env>` | `--sync` | 120s | Batch workload — ไม่มี running pod; sync = manifest ถูก apply |

> เมื่อ `syncSkipped=true`, Stage 17 ออกทันที — ไม่มีการเรียก `argocd app wait`
> `argocd.call` sync ใน Stage 14 ก็มี wait (timeout สั้นกว่า) ในส่วนของ initial sync ด้วย

---

## แผนผัง Security Gate Flow

แผนผังด้านล่างแสดงการทำงานของ security gates ทั้งหมดรวมถึง Trivy FS, Gitleaks, SonarQube และ Trivy Image scan

```mermaid
flowchart LR
    SCAN["Security Scans\n(parallel, when doScan)"] --> GL["Gitleaks\nSecret detection\nGate: secrets = 0"]
    SCAN --> TFS["Trivy FS\nFilesystem CVE scan\nGate: CRITICAL/HIGH <= threshold\n(intermediate)"]
    SCAN --> SQ["SonarQube\nCode quality\nGate: Security/Reliability <= B\nCoverage >= 50%, Dup <= 10%\nStrict: bugs=0 AND vulns=0"]

    GL --> CGATE{"Quality Gate\n(combined)"}
    TFS --> CGATE
    SQ --> CGATE

    CGATE -->|All pass| CONTINUE_1(["Continue to build"])
    CGATE -->|"scan-only + any fail"| AUTO_UNSTABLE(["Mark UNSTABLE\n(no prompt)\nPipeline ends — no build"])                                           
    CGATE -->|"other mode + any fail"| ZIP_AND_BOT

    ZIP_AND_BOT["1. Zip reports\n2. sendScanGateToDiscord (zip attachment)\n3. sendScanGatePromptToBot (bot embed+buttons)"]
    ZIP_AND_BOT --> QUALITY_INPUT{{"input(id:QualityGate)\n1 hour timeout"}}
    QUALITY_INPUT -->|Proceed| QUALITY_UNSTABLE(["UNSTABLE\ncontinue build"])
    QUALITY_INPUT -->|Abort| FAIL_1(["FAILED"])

    CONTINUE_1 --> BUILD["Build Docker Image"]
    QUALITY_UNSTABLE --> BUILD

    BUILD --> TRIVY_IMG["Trivy Image Scan\nFINAL gate\nwhen: doBuild and doScan"]
    TRIVY_IMG --> IMG_GATE{"Image Gate"}
    IMG_GATE -->|Pass| DEPLOY(["Continue to deploy"])
    IMG_GATE -->|"Fail + already UNSTABLE"| DEPLOY
    IMG_GATE -->|"Fail + clean pipeline"| IMG_ZIP["zip scan reports\n(scanZipPath was null — Quality Gate passed)\nsendScanGateToDiscord (zip attachment)"]
    IMG_ZIP --> IMG_BOT["sendScanGatePromptToBot\ntrivyImageFailed=true\ninputId=TrivyImageGate"]
    IMG_BOT --> IMG_INPUT{{"input(id:TrivyImageGate)"}}
    IMG_INPUT -->|Proceed| IMG_UNSTABLE(["UNSTABLE + Deploy"])
    IMG_INPUT -->|Abort| FAIL_2(["FAILED"])
```

---

## Semantic Release Flow

แผนผังด้านล่างแสดงขั้นตอนการทำงานของ semantic release ตั้งแต่ guard check ไปจนถึงการสร้าง git tag

```mermaid
flowchart TD
    TRIGGER(["Git Push / Manual Run"]) --> MANUAL_CHECK

    MANUAL_CHECK{"isManualRun?"}
    MANUAL_CHECK -->|"Yes — ข้าม guard"| CREATE_RELEASE
    MANUAL_CHECK -->|No| GUARD

    GUARD["hasReleaseWorthyChanges()\nดึง git log ตั้งแต่ tag ล่าสุด\nเขียนลง commits_since_last_tag.txt"]
    GUARD --> NO_TAG_CHECK

    NO_TAG_CHECK{"มี tag ก่อนหน้า?"}
    NO_TAG_CHECK -->|"ไม่มีเลย → ถือว่า release-worthy"| CREATE_RELEASE
    NO_TAG_CHECK -->|มี| PATTERN_CHECK

    PATTERN_CHECK{"ตรวจสอบ commit patterns:\nfeat:|fix:|perf:|revert:\ntype(scope)!:\nBREAKING CHANGE:\nrelease: vX.Y.Z"}
    PATTERN_CHECK -->|"ไม่พบ pattern ใดๆ"| NOT_BUILT(["NOT_BUILT\npipeline หยุด"])
    PATTERN_CHECK -->|"พบ pattern อย่างน้อย 1 รายการ"| CREATE_RELEASE

    CREATE_RELEASE{"customVersion\nถูกระบุ?"}
    CREATE_RELEASE -->|"ใช่ — manual path"| CUSTOM_VALIDATE
    CREATE_RELEASE -->|"ไม่ใช่ — auto path"| AUTO_SR

    CUSTOM_VALIDATE["ตรวจสอบ semver format\n(x.y.z หรือ x.y.z-suffix)"]
    CUSTOM_VALIDATE -->|"ผิด format"| ERROR(["error — pipeline fail"])
    CUSTOM_VALIDATE -->|"ถูก format"| TAG_EXISTS

    TAG_EXISTS{"tag vX.Y.Z\nมีอยู่แล้ว?"}
    TAG_EXISTS -->|"ใช่ — reuse"| RETURN_VERSION(["คืนค่า version\nรัน build ต่อ"])
    TAG_EXISTS -->|ไม่มี| OLDER_CHECK

    OLDER_CHECK{"version เก่ากว่า\nlatest tag?"}
    OLDER_CHECK -->|"ใช่ — build only"| RETURN_VERSION
    OLDER_CHECK -->|"ไม่ใช่ — สร้าง tag ใหม่"| CONFIRM_INPUT

    CONFIRM_INPUT{{"Jenkins input()\nAbout to create Git Tag vX.Y.Z\ntimeout: 5 MINUTES"}}
    CONFIRM_INPUT -->|"ยืนยัน Proceed"| CREATE_TAG
    CONFIRM_INPUT -->|"ยกเลิก / timeout"| ABORTED(["ABORTED"])

    CREATE_TAG["git tag -a vX.Y.Z\ngit push origin vX.Y.Z\n(annotated tag)"]
    CREATE_TAG --> RETURN_VERSION

    AUTO_SR["npx semantic-release\n--ci --branch $BRANCH_NAME\nวิเคราะห์ commits\nbump version อัตโนมัติ"]
    AUTO_SR --> READ_TAG["git describe --tags --abbrev=0\nอ่าน tag ใหม่"]
    READ_TAG --> TAG_FOUND{"พบ tag?"}
    TAG_FOUND -->|ไม่พบ| DEFAULT_VERSION(["คืนค่า '0.0.0'"])
    TAG_FOUND -->|พบ| STRIP_V["strip 'v' prefix\nคืนค่า version string"]
    STRIP_V --> RETURN_VERSION
```

---

## ตาราง Commit Pattern และผลลัพธ์ Pipeline

ตารางด้านล่างสรุปว่า commit type ใดที่ trigger pipeline และ version bump แบบใด

| Commit prefix | ตรวจพบด้วย pattern | Version bump | pipeline รัน? |
|---|---|---|:---:|
| `feat:` หรือ `feat(scope):` | `^(feat)(\([^)]+\))?:` | minor (0.x.0) | ใช่ |
| `fix:` หรือ `fix(scope):` | `^(fix)(\([^)]+\))?:` | patch (0.0.x) | ใช่ |
| `perf:` | `^(perf)(\([^)]+\))?:` | patch (0.0.x) | ใช่ |
| `revert:` | `^(revert)(\([^)]+\))?:` | patch (0.0.x) | ใช่ |
| `feat!:` / `fix!:` / `type(scope)!:` | `^([a-z]+)(\([^)]+\))?!:` | major (x.0.0) | ใช่ |
| `BREAKING CHANGE:` ใน body | `^BREAKING CHANGE(S)?:` | major (x.0.0) | ใช่ |
| `release: vX.Y.Z` | `release:[[:space:]]v?[0-9]+\.[0-9]+\.[0-9]+` | (manual marker) | ใช่ |
| `docs:` | ไม่มี pattern | ไม่ bump | ไม่ — NOT_BUILT |
| `chore:` | ไม่มี pattern | ไม่ bump | ไม่ — NOT_BUILT |
| `style:` | ไม่มี pattern | ไม่ bump | ไม่ — NOT_BUILT |
| `test:` | ไม่มี pattern | ไม่ bump | ไม่ — NOT_BUILT |
| `refactor:` | ไม่มี pattern | ไม่ bump | ไม่ — NOT_BUILT |
| `ci:` | ไม่มี pattern | ไม่ bump | ไม่ — NOT_BUILT |
| `build:` | ไม่มี pattern | ไม่ bump | ไม่ — NOT_BUILT |
| `[skip ci]` | ไม่มี pattern | ไม่ bump | ไม่ — NOT_BUILT |

---

## ตาราง Version Bump Rules

| การเปลี่ยนแปลง | ตัวอย่าง version ก่อน | ตัวอย่าง version หลัง | เงื่อนไข |
|---|---|---|---|
| major bump | `1.2.3` | `2.0.0` | `feat!:` หรือ `BREAKING CHANGE:` |
| minor bump | `1.2.3` | `1.3.0` | `feat:` |
| patch bump | `1.2.3` | `1.2.4` | `fix:`, `perf:`, `revert:` |
| ไม่ bump | `1.2.3` | `1.2.3` | `docs:`, `chore:`, `style:` เป็นต้น |
| default fallback | (ไม่มี tag) | `0.0.0` | ไม่มี tag ใดๆ ในโปรเจกต์ |

---

## ตาราง Discord Notification Summary

| เหตุการณ์ | ฟังก์ชัน | Transport | เมื่อไหร่ | สี Embed |
|---|---|---|---|---|
| Quality gate ล้มเหลว — zip | `sendScanGateToDiscord` | Discord webhook (multipart) | Quality Gate stage, scan ล้มเหลว, mode != scan-only | N/A (file attachment เท่านั้น) |
| Quality gate ล้มเหลว — prompt | `sendScanGatePromptToBot` | HTTP POST to bot `/send-scan-gate` | Quality Gate stage, หลังส่ง zip | Orange (0xFF9900) |
| Trivy image gate ล้มเหลว — prompt | `sendScanGatePromptToBot` | HTTP POST to bot `/send-scan-gate` | Trivy Image stage, fail + clean pipeline | Orange (0xFF9900) |
| autoSync=No gate เปิด | `sendSyncPromptToBot` | HTTP POST to bot `/send-sync-prompt` | Stage 14, app ลงทะเบียนแล้ว รอ input | Blue (3447003) |
| Sync ได้รับอนุมัติ + เสร็จสิ้น | `sendSyncResultToDiscord result=proceed` | Discord webhook | Sync proceed path | Green (3066993) |
| Sync ถูกข้ามโดยผู้ใช้ | `sendSyncResultToDiscord result=skip` | Discord webhook | ผู้ใช้ abort input | Gray (9807270) |
| Sync หมดเวลา | `sendSyncResultToDiscord result=timeout` | Discord webhook | 30-minute timeout เกิน | Yellow (16776960) |
| ผลลัพธ์ build/deploy สุดท้าย | `discordNotifier` ผ่าน `ciPostProcess` | Discord webhook | post: always | ขึ้นอยู่กับ status (ดูด้านล่าง) |

**สี `discordNotifier` embed ตาม status:**

| สถานะ | ชื่อ embed | สี | ค่าทศนิยม |
|---|---|---|---|
| SUCCESS (deploy) | `DEPLOYMENT SUCCESS` | Green | 3066993 |
| SUCCESS + syncSkipped | `DEPLOYMENT SKIPPED` | Gray | 9807270 |
| SUCCESS_ABORTED | `DEPLOYMENT SUCCESS (Pipeline Aborted)` | Green | 3066993 |
| SUCCESS_FAILED_POST | `DEPLOYMENT SUCCESS (Post-step Failed)` | Orange | 16766720 |
| UNSTABLE | `PIPELINE UNSTABLE` | Orange | 16766720 |
| FAILURE | `DEPLOYMENT FAILED` | Red | 15158332 |
| ABORTED | `PIPELINE ABORTED` | Gray | 9807270 |

**Suppress logic ใน `discordNotifier`:**
- `NOT_BUILT` → suppress เสมอ
- `SUCCESS` + ไม่มี deploy → suppress
- `SUCCESS` + deploy + non-manual + non-important commit → suppress (เฉพาะ `feat:`, `fix:`, `perf:`, `release:`, `hotfix:`, `revert:` ที่ trigger notification)
