# Jenkins Pipeline Flowchart

## Stage Flow Overview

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

## Quality Gate Discord Flow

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

## autoSync=No Gate Detail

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

## Pipeline Mode Matrix

| mode | doScan | doBuild | doDeploy (app) | deployCronJobs | doCronOnly |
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

> `deployCronJobs` is computed automatically from the mode — not a UI parameter.
> `doCronOnly` = in DEPLOY_CRONJOB_MODES AND NOT in DEPLOY_API_MODES.
> Default config mode (no param override): `build-deploy-all`. There is no `full` mode.

---

## Manifest Update Flow (kustomize.groovy)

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

## Manifest Repository Structure

```
manifest-repo/   (branch: <projectName>-manifest)
├── base/
│   ├── app/                          workload resources (Deployment or Rollout + Service + scalers)
│   │   ├── kustomization.yaml        lists resource files
│   │   ├── kustomize-config.yaml     name reference config
│   │   ├── deployment.yaml           standard rolling update
│   │   │   (OR rollout.yaml)         canary path
│   │   ├── service.yaml              (OR service-stable.yaml + service-canary.yaml)
│   │   ├── hpa.yaml / vpa.yaml / scaledobject.yaml
│   │   ├── analysis-template-newman.yaml
│   │   ├── analysis-template-prometheus.yaml
│   │   ├── rbac-analysis-job.yaml
│   │   └── pvc-logs.yaml             if enableLogPvc=Yes
│   └── cronjob/                      CronJob resources only
│       ├── kustomization.yaml
│       ├── cronjob-<project>-<name1>.yaml
│       └── cronjob-<project>-<name2>.yaml
└── overlays/
    ├── test/
    │   ├── app/                       ArgoCD: <project>-app-test
    │   │   ├── kustomization.yaml     → ../../../base/app
    │   │   └── patch-overrides.yaml   written by OverlayUpdater
    │   └── cronjob/                   ArgoCD: <project>-cronjob-test
    │       ├── kustomization.yaml     → ../../../base/cronjob
    │       └── patch-overrides.yaml   written by OverlayUpdater
    ├── dev/  (same structure)
    ├── poc/  (same structure)
    ├── uat/  (same structure)
    └── prd/  (same structure)
```

---

## ArgoCD Apps per Mode

| mode(s) | ArgoCD apps registered and synced |
|---|---|
| `scan-build-deploy-all` / `build-deploy-all` / `deploy-all` | `<project>-app-<env>` + `<project>-cronjob-<env>` |
| `scan-build-deploy-app` / `build-deploy-app` / `deploy-app` | `<project>-app-<env>` only |
| `scan-build-deploy-cronjob` / `build-deploy-cronjob` / `deploy-cronjob` | `<project>-cronjob-<env>` only |

> autoSync=No gate applies only when `doDeploy=true` (app path).
> `doCronOnly=true` modes always sync immediately (no manual gate).

---

## Health Check Strategy

| ArgoCD App | `argocd app wait` condition | Timeout | Reason |
|---|---|---|---|
| `<project>-app-<env>` | `--health` | 300s | Running pod — must wait for pod to become healthy |
| `<project>-cronjob-<env>` | `--sync` | 120s | Batch workload — no running pod; sync = manifest applied |

> When `syncSkipped=true`, Stage 17 returns immediately — no `argocd app wait` is called.
> The `argocd.call` sync in Stage 14 also does a wait (shorter timeout) as part of the initial sync.

---

## Security Gate Flow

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

The diagram below shows the full version-tagging flow from the Guard check through to a git tag being created.

```mermaid
flowchart TD
    TRIGGER(["Git Push / Manual Run"]) --> MANUAL_CHECK

    MANUAL_CHECK{"isManualRun?"}
    MANUAL_CHECK -->|"Yes — skip guard"| CREATE_RELEASE
    MANUAL_CHECK -->|No| GUARD

    GUARD["hasReleaseWorthyChanges()\ngit log since last tag\nwrite commits_since_last_tag.txt"]
    GUARD --> NO_TAG_CHECK

    NO_TAG_CHECK{"Any previous tag?"}
    NO_TAG_CHECK -->|"None — treat as release-worthy"| CREATE_RELEASE
    NO_TAG_CHECK -->|"Tags exist"| PATTERN_CHECK

    PATTERN_CHECK{"Check commit patterns:\nfeat:/fix:/perf:/revert:\ntype(scope)!:\nBREAKING CHANGE:\nrelease: vX.Y.Z"}
    PATTERN_CHECK -->|"No pattern found"| NOT_BUILT(["NOT_BUILT\npipeline stops"])
    PATTERN_CHECK -->|"At least one pattern found"| CREATE_RELEASE

    CREATE_RELEASE{"customVersion\nprovided?"}
    CREATE_RELEASE -->|"Yes — manual path"| CUSTOM_VALIDATE
    CREATE_RELEASE -->|"No — auto path"| AUTO_SR

    CUSTOM_VALIDATE["Validate semver format\n(x.y.z or x.y.z-suffix)"]
    CUSTOM_VALIDATE -->|"Invalid format"| ERROR(["error — pipeline FAILED"])
    CUSTOM_VALIDATE -->|"Valid"| TAG_EXISTS

    TAG_EXISTS{"Tag vX.Y.Z\nalready exists?"}
    TAG_EXISTS -->|"Yes — reuse"| RETURN_VERSION(["Return version\ncontinue build"])
    TAG_EXISTS -->|"No"| OLDER_CHECK

    OLDER_CHECK{"customVersion older\nthan latest tag?"}
    OLDER_CHECK -->|"Yes — build only\nno tag created"| RETURN_VERSION
    OLDER_CHECK -->|"No — will create new tag"| CONFIRM_INPUT

    CONFIRM_INPUT{{"Jenkins input()\nAbout to create Git Tag vX.Y.Z\ntimeout: 5 MINUTES"}}
    CONFIRM_INPUT -->|"Proceed (Create Tag)"| CREATE_TAG
    CONFIRM_INPUT -->|"Cancel or timeout"| ABORTED(["ABORTED"])

    CREATE_TAG["git tag -a vX.Y.Z\ngit push origin vX.Y.Z\n(annotated tag)"]
    CREATE_TAG --> RETURN_VERSION

    AUTO_SR["npx semantic-release\n--ci --branch BRANCH_NAME\nanalyse commits\nauto-bump version"]
    AUTO_SR --> READ_TAG["git describe --tags --abbrev=0\nread new tag"]
    READ_TAG --> TAG_FOUND{"Tag found?"}
    TAG_FOUND -->|"No"| DEFAULT_VERSION(["Return '0.0.0'"])
    TAG_FOUND -->|"Yes"| STRIP_V["strip 'v' prefix\nreturn version string"]
    STRIP_V --> RETURN_VERSION
```

---

## Commit Pattern — Pipeline Behavior

| Commit Prefix | Version Bump | Triggers Pipeline | Example |
|---|---|:---:|---|
| `feat:` or `feat(scope):` | minor (0.x.0) | Yes | `feat: add user login` |
| `fix:` or `fix(scope):` | patch (0.0.x) | Yes | `fix: resolve null pointer` |
| `perf:` | patch (0.0.x) | Yes | `perf: optimize query` |
| `revert:` | patch (0.0.x) | Yes | `revert: revert feat: add login` |
| `feat!:` / `fix!:` / `type(scope)!:` | major (x.0.0) | Yes | `feat!: remove legacy API` |
| `BREAKING CHANGE:` in body | major (x.0.0) | Yes | commit body contains `BREAKING CHANGE:` |
| `release: vX.Y.Z` | (manual marker) | Yes | `release: v1.2.3` |
| `docs:` | no bump | No — NOT_BUILT | `docs: update readme` |
| `chore:` | no bump | No — NOT_BUILT | `chore: update deps` |
| `style:` | no bump | No — NOT_BUILT | `style: fix indentation` |
| `test:` | no bump | No — NOT_BUILT | `test: add auth tests` |
| `refactor:` | no bump | No — NOT_BUILT | `refactor: extract helpers` |
| `ci:` | no bump | No — NOT_BUILT | `ci: update workflow` |
| `build:` | no bump | No — NOT_BUILT | `build: update webpack` |
| `[skip ci]` in message | no bump | No — NOT_BUILT | any message with `[skip ci]` |

---

## Version Bump Rules

| Change type | Example: before | Example: after | Condition |
|---|---|---|---|
| major bump | `1.2.3` | `2.0.0` | `feat!:`, `fix!:`, `type(scope)!:`, or `BREAKING CHANGE:` in body |
| minor bump | `1.2.3` | `1.3.0` | `feat:` or `feat(scope):` |
| patch bump | `1.2.3` | `1.2.4` | `fix:`, `fix(scope):`, `perf:`, `revert:` |
| no bump | `1.2.3` | `1.2.3` | `docs:`, `chore:`, `style:`, `test:`, `refactor:`, `ci:`, `build:`, `[skip ci]` |
| default fallback | (no tags) | `0.0.0` | No git tags exist in the project; semantic-release returns no version |

---

## Discord Notification Summary

| Event | Function | Transport | When | Embed Color |
|---|---|---|---|---|
| Quality gate failed — zip (`scan-reports-sast-*`) | `sendScanGateToDiscord` | Discord webhook (multipart) | Quality Gate stage, scan failed, mode != scan-only | N/A (file attachment only) |
| Quality gate failed — prompt | `sendScanGatePromptToBot` | HTTP POST to bot `/send-scan-gate` | Quality Gate stage, after zip sent | Orange (0xFF9900) |
| Trivy image gate failed — zip (`scan-reports-image-*`) + prompt | `sendScanGateToDiscord` + `sendScanGatePromptToBot` | webhook + HTTP POST | Trivy Image stage, fail + clean pipeline (scanZipPath==null) | Orange (0xFF9900) |
| DAST gate failed — zip (`scan-reports-dast-*`) + prompt | `sendScanGateToDiscord` + `sendScanGatePromptToBot` | webhook + HTTP POST | DAST stage, ZAP scan failed | Orange (0xFF9900) |
| autoSync=No gate open | `sendSyncPromptToBot` | HTTP POST to bot `/send-sync-prompt` | Stage 14, app registered, awaiting input | Blue (3447003) |
| Sync approved + completed | `sendSyncResultToDiscord result=proceed` | Discord webhook | Sync proceed path | Green (3066993) |
| Sync skipped by user | `sendSyncResultToDiscord result=skip` | Discord webhook | User aborted input | Gray (9807270) |
| Sync timed out | `sendSyncResultToDiscord result=timeout` | Discord webhook | 30-min timeout exceeded | Yellow (16776960) |
| Build/deploy final result | `discordNotifier` via `ciPostProcess` | Discord webhook | post: always | Varies by status (see below) |

**`discordNotifier` embed colors by status:**

| Status | Title | Color | Decimal |
|---|---|---|---|
| SUCCESS (deploy) | `DEPLOYMENT SUCCESS` | Green | 3066993 |
| SUCCESS + syncSkipped | `DEPLOYMENT SKIPPED` | Gray | 9807270 |
| SUCCESS_ABORTED | `DEPLOYMENT SUCCESS (Pipeline Aborted)` | Green | 3066993 |
| SUCCESS_FAILED_POST | `DEPLOYMENT SUCCESS (Post-step Failed)` | Orange | 16766720 |
| UNSTABLE | `PIPELINE UNSTABLE` | Orange | 16766720 |
| FAILURE | `DEPLOYMENT FAILED` | Red | 15158332 |
| ABORTED | `PIPELINE ABORTED` | Gray | 9807270 |

**Suppress logic in `discordNotifier`:**
- `NOT_BUILT` → always suppressed
- `SUCCESS` + env in `[dev, poc, test]` → suppressed (silent envs; FAILURE/UNSTABLE/ABORTED still alert)
- `SUCCESS` + no deploy → suppressed
- `SUCCESS` + deploy + non-manual + non-important commit → suppressed (only `feat:`, `fix:`, `perf:`, `release:`, `hotfix:`, `revert:` trigger notification)
