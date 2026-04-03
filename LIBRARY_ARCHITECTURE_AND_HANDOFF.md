# Jenkins Shared Library — Architecture & Knowledge Transfer

This document is the primary knowledge-transfer reference for the DevSecOps Jenkins Shared Library. It covers architecture, every pipeline stage, every source file, and the design rationale behind each major decision.

---

## 1. System Architecture

### Infrastructure Overview

- **Jenkins** runs as a Docker container (custom image) on a Linux host provisioned by Ansible
- The Jenkins Docker image bundles all required tooling: Docker Buildx, Kustomize, ArgoCD CLI, Trivy, sonar-scanner, yq, semantic-release, pyenv + Python 3 with reportlab/python-docx/openpyxl for PDF/DOCX/XLSX report generation
- **Docker-out-of-Docker** is used: Jenkins mounts `/var/run/docker.sock` into the container
- Persistent shared caches are mounted as Docker named volumes: `trivy_cache`, `sonar_cache`, `npm_cache`, `yarn_cache`, `pip_cache`
- **ArgoCD** manages Kubernetes deployments by watching the manifest repository
- **GitLab** is the source control and Docker image registry
- The **manifest repository** is a separate GitLab repo on a per-project branch (`${projectName}-manifest`) where Kustomize overlays live
- **Discord Bot** and **Discord Agent** are separate Python services that provide human-in-the-loop gates bridging Jenkins input steps with Discord buttons

### Shared Library Structure

```
vars/               Pipeline step functions — each file is a DSL function callable from Jenkinsfile
src/org/devops/     Shared Groovy classes — helpers and config logic
resources/          K8s manifest templates (.tmpl) and shell/Python scripts
scripts/            Python report generators + utility scripts
jcasc/              Jenkins Configuration as Code (Jinja2 template for jenkins.yaml)
ansible/            Infrastructure roles and playbooks
```

---

## 2. Pipeline End-to-End Flow

All stages are defined in `vars/generalPipeline.groovy`. The entry point is `generalPipeline(cfg)` called from a project's `Jenkinsfile`.

### Pipeline-scope variables

```groovy
def scanGates   = [gitleaks: 'PASS', trivyFs: 'PASS']  // updated by runSecurityScans
def syncSkipped = false                                   // set when autoSync gate is skipped/timed out
def scanZipPath = null  // path to scan zip created at Quality Gate; passed to ciPostProcess
```

### Stage 1 — Setup & Checkout

Detects whether the run is manual or triggered by a GitLab push. Calls `ConfigParser.resolveRuntimeConfig(config, params)` to resolve all flags from YAML config + UI parameters. Checks out source code. Calls `ciSetup(config)` to generate `release.config.js`. Validates that no tracked repository files were modified by CI setup.

### Stage 2 — Guard: Release-worthy Changes

For non-manual runs, calls `versioning.hasReleaseWorthyChanges()` which scans git log since the last tag for conventional commits (`feat:`, `fix:`, `perf:`, `revert:`, breaking changes, `release: vX.Y.Z`). Aborts with `NOT_BUILT` if none are found.

### Stage 3 — Prepare Workspace For Test

Runs `prepareWorkspace(config)` inside a language-specific Docker image (node:X / python:X / golang:X from config). Installs dependencies (`yarn install`, `npm install`, `pip install`, `go mod download`). Uses `--volumes-from` to share the persistent cache volumes.

### Stage 4 — Unit Test

Calls `prepareWorkspace.runTests(config)` in the same Docker context. Skips gracefully if no test files are found. Frontend runs `jest --coverage`, Go runs `go test ./...`, Python runs `pytest --coverage`.

### Stage 5 — Security & Quality Scan

Calls `runSecurityScans(config)` which runs three tools in parallel:

- **Trivy FS**: scans the project filesystem for known CVEs in dependencies; gates on CRITICAL/HIGH counts exceeding thresholds
- **Gitleaks**: detects committed secrets; gates on any finding (count > 0 = FAIL)
- **SonarQube**: static analysis; calls `createOrUpdateProject` (creates quality gate conditions, sets permissions, creates/updates webhook), then `analyzeProject` via `sonar-scanner`; runs as background analysis

Returns `[gitleaks: 'PASS'|'FAIL', trivyFs: 'PASS'|'FAIL']`.

### Stage 6 — Quality Gate

Calls `sonarqube.checkQualityGate(promptOnFail: false)` to wait for the SonarQube webhook result (20-minute timeout with API fallback). Strict gate layer: any open bugs or vulnerabilities forces `qgStatus = 'ERROR'` regardless of the configured gate conditions. Archives all scan reports.

Combines all gate results:

- **scan-only mode + any fail**: auto-mark UNSTABLE (no Discord prompt, no user input)
- **Other mode + any fail**:
  1. Creates a zip of all scan reports via `scripts/zip_scan_reports.sh`; stores path in `scanZipPath`
  2. `notifier.sendScanGateToDiscord(...)` — sends the zip file as an attachment to the Discord webhook
  3. `notifier.sendScanGatePromptToBot(config, gateResults)` — HTTP POST to `DISCORD_BOT_URL/send-scan-gate`; the Discord bot posts an embed with "Proceed (Unstable)" and "Abort (Fail)" buttons
  4. `input(id: 'QualityGate', ...)` — blocks the pipeline for up to 1 hour
  5. Proceed → mark UNSTABLE; Abort → FAILED

### Stage 7 — Create Release

Calls `versioning.createRelease(...)`. If `customVersion` is provided, validates semver format and creates a git tag after a confirmation prompt (if newer than the latest tag). Otherwise runs `npx semantic-release` to auto-bump the version based on conventional commits.

### Stage 8 — Setup Buildx

Creates the `mybuilder` Docker Buildx builder with `docker-container` driver if it does not already exist.

### Stage 9 — Build Docker Image

Calls `myDocker.call(...)` which runs `docker buildx build --load` with registry-based layer caching (`--cache-from type=registry` / `--cache-to type=registry,mode=max`). Optionally injects a `.env.production` file for frontend builds from a Jenkins secret file credential. Returns `dockerInfo` map with image tags.

### Stage 10 — Resolve Image for Deploy

Only runs in deploy-only modes (`!doBuild && (doDeploy || doCronOnly)`). Uses `params.customVersion` if provided, otherwise resolves via `git describe --tags --abbrev=0`. Constructs the full `gitlabRegistryImage` URL.

### Stage 11 — Trivy Image Scan & SBOM

Scans the locally-built Docker image (not the remote registry image) for CVEs. Generates PDF/DOCX/XLSX reports in `reports/trivy/image/`. This is the FINAL security gate — it supersedes the Trivy FS result.

Gate logic:
- FAIL and pipeline already UNSTABLE: continue silently (FS gate already prompted)
- FAIL and pipeline was clean: `notifier.sendScanGatePromptToBot(config, [trivyImageFailed: true, inputId: 'TrivyImageGate'])` → bot embed → `input(id: 'TrivyImageGate', ...)`. No zip is sent to Discord for this gate.

After the gate, generates SPDX and CycloneDX SBOMs via `sbom.call(...)`.

### Stage 12 — Push Images

Calls `myDocker.pushToGitlabRegistry(...)` to tag and push the local image to the GitLab Container Registry. Cleans up local images after push.

### Stage 13 — Update Manifests

Calls `updateManifests(config: config, dockerInfo: dockerInfo)` which builds `commonParams` from config and calls `kustomize.groovy`. `kustomize.groovy` orchestrates:

1. `Validation.applyDefaults(config)` — fills in defaults and enables the correct scaler (HPA/VPA/KEDA)
2. `GitOps.cloneAndCheckout(config)` — clones or fetches the manifest repo on the `${projectName}-manifest` branch
3. `BaseGenerator.ensureBase(config, rolloutEnabled)` — regenerates `base/app/` and `base/cronjob/` from `.tmpl` files; creates overlay skeleton directories if missing; commits and pushes
4. `OverlayUpdater.updateOverlay(config, rolloutEnabled)` — generates `patch-overrides.yaml` for the target env; validates with `kustomize build`; commits and pushes
   - deploy-all modes: called twice (app then cronjob with `doCronOnly=true`)
   - single mode: called once

### Stage 14 — Create ArgoCD App & Sync

**autoSync=Yes or cron-only path** (normal): `argocd.call(...)` logs in to ArgoCD, registers the manifest repo, creates/updates each app with `argocd app create --upsert`, then syncs and waits.

**autoSync=No path** (manual gate):
1. `argocd.call(skipSync: true)` — registers apps with `--sync-policy none`; no sync triggered
2. `notifier.sendSyncPromptToBot(config)` — HTTP POST to `DISCORD_BOT_URL/send-sync-prompt` with zone_id, job, build, service, env, build_url; bot posts "Manual Sync Required" embed with Proceed/Skip buttons
3. `timeout(30 MINUTES) { input(id: 'Sync', ...) }` — Jenkins blocks
4. **Proceed**: `argocd.syncApp(...)` per app → `argocd.getAppSyncStatus(...)` → `notifier.sendSyncResultToDiscord(result: 'proceed')` (green embed with sync status field)
5. **Skip**: `syncSkipped = true` → `sendSyncResultToDiscord(result: 'skip')` (gray embed)
6. **Timeout** (`ExceededTimeout`): `syncSkipped = true` → `sendSyncResultToDiscord(result: 'timeout')` (yellow embed)

### Stage 15 — DAST Scan & Canary Promotion

Guards: `dastScan == 'Yes' && deployStrategy == 'canary' && !doCronOnly && doDeploy && !syncSkipped`

Waits up to 10 minutes for the ArgoCD app to become Healthy or Suspended (canary paused at 0%). Runs OWASP ZAP: `zap-baseline.py` for frontend, `zap-api-scan.py` (if OpenAPI spec found) for backend. Evaluates HIGH/MEDIUM counts against thresholds.

- PASS: `argocd.actionRollout(resume)` — canary advances through rollout steps
- FAIL: `argocd.actionRollout(abort)` + error — canary is rolled back

### Stage 16 — Auto-Promote Canary

Guards: `deployStrategy == 'canary' && dastScan != 'Yes' && !doCronOnly && doDeploy && !syncSkipped`

When no DAST is configured but canary strategy is active: immediately promotes past 0% via `argocd.actionRollout(resume)`.

### Stage 17 — Health Check & Notify

If `syncSkipped == true`: return early. Otherwise calls `argocdHealthCheck(config, currentImageTag)`:
- App (`doDeploy`): `argocd app wait --health --timeout 300` — waits for pod health
- CronJob (`deployCronJobs` or `doCronOnly`): `argocd app wait --sync --timeout 120` — batch workload has no running pod

### post: always — ciPostProcess

1. `archiveReports()` — archives all generated report files
2. `publishJUnit()` — publishes JUnit XML test results
3. Scan zip: reuses `scanZipPath` (passed from Quality Gate stage) if set; otherwise creates zip fresh if `doScan`
4. `notifier.call(...)` — structured console log notification
5. `notifier.discordNotifier(...)` — Discord embed with optional scan zip attachment; embed title changes to "DEPLOYMENT SKIPPED" when `syncSkipped=true && status=SUCCESS`
6. `myDocker.cleanupBaseImage(dockerInfo)` — removes local Docker images
7. `cleanWs()` — final workspace cleanup

---

## 3. Security Gate Discord Flow

### Quality Gate Flow (when any scan fails and mode != scan-only)

```
Quality Gate stage (Stage 6)
  │
  ├─ zip all scan reports → scanZipPath
  │
  ├─ notifier.sendScanGateToDiscord(webhookCredentialId, ..., scanZipPath)
  │    POST to Discord webhook with multipart form:
  │    payload_json = {"content": "Scan report — build #N"}
  │    file = @scan-reports-<project>-<env>-<build>.zip
  │    (skips silently if no zip file exists)
  │
  ├─ notifier.sendScanGatePromptToBot(config, {gitleaksFailed, trivyFsFailed, sonarFailed, sonarGate})
  │    HTTP POST to DISCORD_BOT_URL/send-scan-gate
  │    Header: X-Bot-Secret
  │    Bot posts embed with:
  │      Title: "Security Gate Failed — Decision Required"
  │      Fields: Zone, Job, Build, InputId (QualityGate), Service, Environment
  │              Gitleaks: PASS/FAIL, Trivy FS: PASS/FAIL, SonarQube: PASS/FAIL
  │              Jenkins: [Open Build](url)
  │      Buttons: "Proceed (Unstable)" / "Abort (Fail)"
  │      Timeout: 3600 seconds (1 hour)
  │
  └─ input(id: 'QualityGate', message: UiHelper.gateMessage(...), ok: 'Proceed (Mark Unstable)')
       Engineer clicks button on Discord → bot calls agent → agent calls Jenkins Input API
       OR engineer replies /gate proceed | /gate abort to the embed
       OR engineer clicks Proceed/Abort directly in Jenkins UI
       Proceed → currentBuild.result = 'UNSTABLE'
       Abort → FlowInterruptedException → pipeline FAILED
```

### Trivy Image Gate (when image scan fails and pipeline not already UNSTABLE)

No zip is sent to Discord for this gate. The engineer is expected to be watching Jenkins at this point.

```
Trivy Image Scan stage (Stage 11)
  │
  ├─ notifier.sendScanGatePromptToBot(config, {trivyImageFailed: true, inputId: 'TrivyImageGate'})
  │    HTTP POST to DISCORD_BOT_URL/send-scan-gate
  │    Bot posts embed with:
  │      Title: "Trivy Image Scan FAILED (FINAL) — Decision Required"
  │      Field: Trivy Image: FAIL — vulnerabilities exceed threshold
  │      Buttons: "Proceed (Unstable)" / "Abort (Fail)"
  │
  └─ input(id: 'TrivyImageGate', ...)
       Proceed → currentBuild.result = 'UNSTABLE'
       Abort → pipeline FAILED
```

---

## 4. autoSync=No Gate — Full Discord Bot Flow

```
Stage 14 — Create ArgoCD App & Sync (autoSync != 'Yes')
  │
  ├─ argocd.call(skipSync: true)
  │    ArgoCD app registered with --sync-policy none
  │    Manifests are in GitOps repo; Kubernetes state is UNCHANGED
  │
  ├─ notifier.sendSyncPromptToBot(config)
  │    HTTP POST to DISCORD_BOT_URL/send-sync-prompt
  │    Header: X-Bot-Secret
  │    Payload: {zone_id, job, build, input_id: 'Sync', service, env, build_url}
  │    Bot posts "Manual Sync Required" embed with Proceed / Skip buttons
  │    Embed includes Zone, Job, Build, InputId, Service, Environment, Jenkins link
  │    SyncView timeout: 1800 seconds (30 minutes)
  │
  ├─ timeout(30 MINUTES) { input(id: 'Sync', ok: 'Proceed') }
  │
  ├─ [PROCEED] User clicks "Proceed" / replies /sync proceed
  │    Bot → call_agent → agent.py /input/{job}/{build}/Sync/proceed
  │    Agent → POST Jenkins .../proceedEmpty Basic Auth
  │    Jenkins resumes
  │    argocd.syncApp(appName, credId) → argocd app sync + wait --sync
  │    argocd.getAppSyncStatus(appName, credId) → parse JSON → "Synced" | "OutOfSync" | "Unknown"
  │    notifier.sendSyncResultToDiscord(result: 'proceed', argoSyncStatus)
  │      ✅ Sync Completed (green) with ArgoCD Sync Status field
  │
  ├─ [SKIP] User clicks "Skip" / replies /sync skip
  │    Bot → call_agent → agent.py /input/{job}/{build}/Sync/abort
  │    syncSkipped = true
  │    notifier.sendSyncResultToDiscord(result: 'skip')
  │      ⏭️ Sync Skipped (gray)
  │
  └─ [TIMEOUT] No response within 30 minutes
       SyncView.on_timeout fires: disables buttons, edits embed to "TIMED OUT"
       Jenkins catches ExceededTimeout → timedOut = true
       syncSkipped = true
       notifier.sendSyncResultToDiscord(result: 'timeout')
         ⏰ Sync Timed Out (yellow)
```

When `syncSkipped == true`:
- DAST stage is skipped
- Auto-Promote Canary stage is skipped
- Health Check stage returns early
- `discordNotifier` embed title becomes "DEPLOYMENT SKIPPED" when `status == SUCCESS`

---

## 5. File-by-File Breakdown

### vars/ (Pipeline Step Functions)

**`generalPipeline.groovy`** — The main pipeline entrypoint. Defines all stages, manages `scanGates`, `syncSkipped`, and `scanZipPath` pipeline-scope variables, and orchestrates all calls to the step functions.

**`ciSetup.groovy`** — Generates `release.config.js` for semantic-release. Configures branches, commit analyzer rules, changelog plugin. Language-specific assets list for git plugin. Validates no tracked files were dirtied.

**`prepareWorkspace.groovy`** — Installs project dependencies inside a language-specific Docker container (shared via `--volumes-from`). `runTests()` discovers and runs unit tests for frontend/Go/Python.

**`runSecurityScans.groovy`** — Runs Trivy FS, Gitleaks, and SonarQube in parallel. Each tool writes its own reports directory. Deploys Python report scripts to `/tmp` alongside `report_utils.py` before executing. Returns gate results map.

**`sonarqube.groovy`** — `createOrUpdateProject`: creates project, quality gate, permissions, and webhook (upsert via `api/webhooks/list` + `api/webhooks/update`). `analyzeProject`: runs `sonar-scanner` with language-specific arguments. `checkQualityGate`: waits for webhook result, applies strict bug/vuln override, generates reports. `collectOverallSummary`: fetches all metrics, issues, hotspots from SonarQube API for report generation.

**`trivy.groovy`** — Scans the built Docker image. Runs `trivy image` with registry authentication. Generates PDF/DOCX/XLSX via Python script. Returns `'PASS'` or `'FAIL'` based on CRITICAL/HIGH thresholds.

**`dastScan.groovy`** — OWASP ZAP scan. Waits for ArgoCD app health. Determines target URL from nodePort, service name, or canary service. Runs ZAP in a Docker container (`ghcr.io/zaproxy/zaproxy:stable`). Evaluates HIGH/MEDIUM risk counts. Returns gate result; throws on FAIL to trigger canary abort.

**`versioning.groovy`** — `createRelease`: runs semantic-release or creates a manual version tag. `hasReleaseWorthyChanges`: inspects git log since last tag for release-triggering commit types.

**`myDocker.groovy`** — Builds Docker image with BuildKit registry cache. `pushToGitlabRegistry`: tags and pushes to GitLab Registry. `cleanupBaseImage`: removes local images after use.

**`kustomize.groovy`** — Entry point for manifest updates. Calls Validation, GitOps, BaseGenerator, OverlayUpdater. Handles deploy-all (two OverlayUpdater calls) vs. single-mode (one call).

**`updateManifests.groovy`** — Assembles `commonParams` from config and deploys to `kustomize.groovy`. Handles canary/blue-green vs. standard strategy defaults (replicas, resources, probes).

**`argocd.groovy`** — `call(...)`: login, register repo, `argocd app create --upsert`, sync and wait (or skip). `syncApp(...)`: on-demand sync for the autoSync=No gate proceed path. `actionRollout(...)`: resume/abort/retry Argo Rollouts. `getAppSyncStatus(...)`: parses `.status.sync.status` from `argocd app get --output json` via Python.

**`argocdHealthCheck.groovy`** — Waits for each ArgoCD app to reach the target state. Apps: `--health --timeout 300`. CronJobs: `--sync --timeout 120`.

**`notifier.groovy`** — `call(...)`: structured console log notification. `discordNotifier(...)`: Discord embed via webhook. `sendScanGateToDiscord(...)`: sends scan zip as webhook file attachment. `sendScanGatePromptToBot(...)`: POSTs to `/send-scan-gate` with all gate result flags. `sendSyncPromptToBot(...)`: POSTs to `/send-sync-prompt`. `sendSyncResultToDiscord(...)`: follow-up embed after sync input resolves (green/gray/yellow).

**`ciPostProcess.groovy`** — Orchestrates post-build cleanup. Archives reports, publishes JUnit, reuses or creates scan zip, calls `notifier.call` and `notifier.discordNotifier`, cleans up Docker images and workspace.

**`sbom.groovy`** — Generates SPDX and CycloneDX SBOMs from the built image using `trivy image --format spdx-json` and `trivy image --format cyclonedx`.

**`ciSetup.groovy`** — Generates `release.config.js` for semantic-release.

**`utils.groovy`** — `gitCheckout(...)`: wraps the `git` step with sslVerify=false and configurable depth. `cleanupBaseImage(...)`: prunes local Docker images. `cleanupWorkspace(...)`: `cleanWs` with configurable cache exclusions.

### src/org/devops/ (Shared Classes)

**`ConfigParser.groovy`** — `resolveRuntimeConfig(cfg, params)`: resolves `deployEnv`, `forceRebuild`, `deployRegistry`, `deployStrategy`, `scalingStrategy`, `autoSync`, `kubeHealthCheck`, `analysis`, `dastScan`, `enableLogPvc`, `pipelineMode`, and all derived flags (`doScan`, `doBuild`, `doDeploy`, `doCronOnly`, `deployCronJobs`). `rolloutSpecFromConfig(cfg)`: builds rollout spec. `toSerializable(obj)`: deep-converts config to plain HashMap/ArrayList for Jenkins CPS compatibility.

**`CredentialConstants.groovy`** — Static final string constants for all Jenkins credential IDs: `GITLAB_PAT`, `GITLAB_DEPLOY`, `FRONTEND_ENV`, `ARGOCD`, `SONAR_TOKEN_ENV`.

**`UiHelper.groovy`** — Static string constants for Jenkins UI parameter descriptions. `gateMessage(title, failedTools, hint)`: builds the multi-line input message shown in the Jenkins UI.

**`kustomize/BaseGenerator.groovy`** — `ensureBase(config, rolloutEnabled)`: clears `base/app/*.yaml` and `base/cronjob/*.yaml`, writes all base resources from `.tmpl` files, creates overlay skeleton directories for all envs, commits and pushes.

**`kustomize/OverlayUpdater.groovy`** — `updateOverlay(config, rolloutEnabled)`: selects overlay directory based on `doCronOnly` flag, cleans old patches, sets kustomize image/namesuffix/namespace, builds `patch-overrides.yaml` (workload patch for app; CronJob patch for cron), runs `kustomize build` validation, commits and pushes.

**`kustomize/GitOps.groovy`** — `cloneAndCheckout(config)`: clones the manifest repo, checkouts or creates the manifest branch.

**`kustomize/RolloutHelper.groovy`** — `stepsBlock(config)`: renders the canary steps YAML block. `canaryPatch(config)`: renders the full Rollout strategy patch. `kedaTriggersBlock(config)`: renders KEDA trigger YAML. `renderAnalysisStep(...)`: renders analysis step with template args.

**`kustomize/Utils.groovy`** — `tmpl(path, vars)`: loads a `.tmpl` resource file and substitutes `{{KEY}}` placeholders. `gitCommitAndPush(branch, message)`: adds, commits, and pushes with retry+rebase logic (up to 10 attempts).

**`kustomize/Validation.groovy`** — `applyDefaults(config)`: validates required fields, applies scaling strategy (HPA/VPA/KEDA with env-based defaults), fills in port/image/namespace defaults, configures scaler-specific fields. `isRolloutEnabled(config)`: checks if rollout is configured.

---

## 6. Manifest Repository Structure

```
manifest-repo/  (branch: <projectName>-manifest)
├── base/
│   ├── app/                              workload resources (generated by BaseGenerator)
│   │   ├── kustomization.yaml            lists all resource files
│   │   ├── kustomize-config.yaml         name reference configuration
│   │   ├── deployment.yaml               standard rolling update (OR rollout.yaml for canary)
│   │   ├── service.yaml                  (OR service-stable.yaml + service-canary.yaml for canary)
│   │   ├── hpa.yaml / vpa.yaml / scaledobject.yaml   per scalingStrategy setting
│   │   ├── analysis-template-newman.yaml Argo Rollouts Newman analysis
│   │   ├── analysis-template-prometheus.yaml Argo Rollouts Prometheus analysis
│   │   ├── rbac-analysis-job.yaml        RBAC for analysis jobs
│   │   └── pvc-logs.yaml                 if enableLogPvc=Yes
│   └── cronjob/                          CronJob resources only (generated by BaseGenerator)
│       ├── kustomization.yaml
│       ├── cronjob-<project>-<name1>.yaml
│       └── cronjob-<project>-<name2>.yaml
└── overlays/
    ├── test/
    │   ├── app/                          ArgoCD app: <project>-app-test
    │   │   ├── kustomization.yaml        references: ../../../base/app
    │   │   └── patch-overrides.yaml      written by OverlayUpdater; workload patch
    │   └── cronjob/                      ArgoCD app: <project>-cronjob-test
    │       ├── kustomization.yaml        references: ../../../base/cronjob
    │       └── patch-overrides.yaml      written by OverlayUpdater; CronJob patch
    ├── dev/    (same structure as test/)
    ├── poc/    (same structure as test/)
    ├── uat/    (same structure as test/)
    └── prd/    (same structure as test/)
```

**Key rule**: `base/app/` never contains CronJob resources. `base/cronjob/` never contains Deployment/Rollout/Service resources. Each overlay `patch-overrides.yaml` patches only the resources in its corresponding base.

---

## 7. ArgoCD App Naming

| App Type | ArgoCD App Name |
|----------|----------------|
| API/frontend workload | `${projectName}-app-${deployEnv}` |
| CronJob workload | `${projectName}-cronjob-${deployEnv}` |

Examples for project `backend-api` in `prd`:
- `backend-api-app-prd`
- `backend-api-cronjob-prd`

The manifest repo branch is always `${projectName}-manifest`. The ArgoCD app path is `overlays/${deployEnv}/app` or `overlays/${deployEnv}/cronjob`.

---

## 8. Discord Bot Architecture

### bot.py (central bot)

- **Runtime**: asyncio combining `discord.py` gateway client and `aiohttp.web` HTTP server on `:5000`
- **`zones.json`**: maps `zone_id` → `{agent_url, description}` — one entry per Jenkins deployment zone
- **`SyncView`**: Discord UI button view for the autoSync=No gate. Timeout: 1800 seconds. Buttons: "Proceed" / "Skip". After action: disables buttons, updates embed, calls `self.stop()` to cancel timeout timer
- **`ScanGateView`**: Discord UI button view for Quality Gate and Trivy Image Gate. Timeout: 3600 seconds. Buttons: "Proceed (Unstable)" / "Abort (Fail)". After action: disables buttons, updates embed, calls `self.stop()`
- **HTTP endpoint `/send-sync-prompt`** (POST): called by `notifier.sendSyncPromptToBot`. Validates `X-Bot-Secret`. Looks up zone. Posts `SyncView` embed to the configured Discord channel
- **HTTP endpoint `/send-scan-gate`** (POST): called by `notifier.sendScanGatePromptToBot`. Posts `ScanGateView` embed. Detects `input_id == 'TrivyImageGate'` for a different embed title/fields
- **`on_message`**: handles `/sync proceed|skip` and `/gate proceed|abort` text commands. Must be a **reply** to the corresponding embed. Extracts zone/job/build/inputId from the embed fields

### agent.py (per-zone sidecar)

- **Runtime**: FastAPI on `:8000` (binds `127.0.0.1` by default)
- Deployed alongside each Jenkins instance (one per zone/cluster)
- **`POST /input/{job}/{build_number}/{input_id}/proceed`**: calls `POST Jenkins/.../proceedEmpty` with Basic Auth
- **`POST /input/{job}/{build_number}/{input_id}/abort`**: calls `POST Jenkins/.../abort` with Basic Auth
- **`GET /health`**: liveness probe
- Validates `X-Secret` header against `AGENT_SECRET` env var

### Call chain

```
Jenkins notifier.sendSyncPromptToBot / sendScanGatePromptToBot
  → HTTP POST bot:5000/send-sync-prompt | /send-scan-gate
    → Bot posts embed to Discord channel
      → Engineer clicks button (or sends /sync | /gate text reply)
        → SyncView._act / ScanGateView._act / on_message
          → call_agent: POST agent_url/input/{job}/{build}/{inputId}/proceed|abort
            → Agent: POST Jenkins .../proceedEmpty|abort (Basic Auth)
              → Jenkins input() step resumes or aborts
```

---

## 9. Code Design Rationale

**Why a single `patch-overrides.yaml` per overlay?** Kustomize's `patches` list can handle multiple patches, but a single file avoids order dependency issues and makes the diff in the manifest repo easier to review.

**Why separate `base/app/` and `base/cronjob/`?** CronJobs and Deployments/Rollouts have completely different structures. Keeping them in separate base directories prevents accidental cross-contamination in patch files and makes each ArgoCD app track a minimal set of resources.

**Why `OverlayUpdater` calls `kustomize build . > rendered.yaml` before committing?** Fail-fast validation: if the patch is malformed, the error surfaces in Jenkins before the bad manifest reaches ArgoCD. Without this, ArgoCD would fail after sync, which is harder to debug.

**Why `Utils.substitute()` with `{{KEY}}` instead of Groovy GStrings in templates?** The `.tmpl` files are loaded as raw strings via `libraryResource()`. Using explicit placeholder substitution makes the template format language-agnostic and avoids Groovy template compilation inside the Groovy/CPS serialization boundary.

**Why two separate Discord tokens (bot token + webhook URL)?** The bot token is for the interactive gateway (buttons, text commands). The webhook URL is for one-way push notifications (scan zip attachment, sync result embeds). They have different permission models and the webhook doesn't require a running bot instance.

**Why is `scanZipPath` a pipeline-scope variable rather than passed between functions?** Jenkins pipeline variables need to cross the CPS/Groovy serialization boundary. Passing it explicitly as a parameter to `ciPostProcess` keeps the flow explicit and avoids closure capture issues.

**Why `self.stop()` after a button click in `SyncView`/`ScanGateView`?** Without `self.stop()`, `on_timeout` fires 30/60 minutes later and overwrites the embed that already shows the user's decision result with a "TIMED OUT" message. Calling `self.stop()` immediately after a successful button action cancels the internal timeout task.

---

## 10. How to Extend

### Adding a New Scan Tool

1. Add a new parallel branch to `vars/runSecurityScans.groovy`
2. Add the tool's gate result key to the returned map
3. In `vars/generalPipeline.groovy` Quality Gate stage, read the new key and include it in `anyFailed`
4. Add the tool's report files to `archiveArtifacts` patterns in `vars/ciPostProcess.groovy`
5. If the tool needs a Python report generator, add the script to `scripts/` and call it via `writeReportScripts()`

### Adding a New Pipeline Mode

1. Add the mode string to `SCAN_MODES`, `BUILD_MODES`, `DEPLOY_API_MODES`, or `DEPLOY_CRONJOB_MODES` lists in `ConfigParser.groovy` as appropriate
2. Add the mode to the `choices` list in `vars/generalPipeline.groovy` parameters block
3. Update `UiHelper.groovy` if the description string needs updating
4. Update `DEPLOY_MODES`, `BUILD_MODES`, `SCAN_MODES` lists in `vars/notifier.groovy` to match
5. Update the pipelineMode matrix in `CLAUDE.md` and `Pipeline_flowchart.md`

### Adding a New Discord Notification Type

1. Add a new function to `vars/notifier.groovy` (e.g., `sendNewEventToBot` or `sendNewEventToDiscord`)
2. Add a corresponding HTTP endpoint in `discord-jenkins-bot/bot/bot.py` with a new View class if buttons are needed
3. Register the new endpoint in `main()` under `app.router.add_post(...)`
4. Call the notifier function from `vars/generalPipeline.groovy` at the appropriate stage
5. Document the new event in the Discord Notification Summary table

### Adding a New Kubernetes Resource Type

1. Create a new `.tmpl` file in `resources/org/devops/kustomize/base/` using `{{PLACEHOLDER}}` syntax
2. Update `BaseGenerator.groovy` to conditionally add the filename to `appResourceList` or `cronResourceList`
3. Add the `u.write(...)` call to render the template with the appropriate placeholder values
4. If the resource requires an overlay patch, update `OverlayUpdater.groovy`

### Adding a New Zone (Multi-Jenkins Deployment)

1. Deploy a new `agent/` instance pointing at the new Jenkins
2. Add an entry to `discord-jenkins-bot/bot/zones.json`: `{"zone_id": "NewZone", "agent_url": "...", "description": "..."}`
3. Restart the bot container
4. In the project config YAML, set `projectZoneName: 'NewZone'`

---

## 11. Anti-patterns

**Do not use `env.X` for pipeline config values.** `config.X` is the resolved, validated value. `env.X` may be unset, stale, or overridden by JCasC globals.

**Do not add credentials inline.** Always add them to `CredentialConstants.groovy` and reference them by constant name.

**Do not write CronJob patches to `base/app/` or `overlays/<env>/app/`.** CronJob resources live exclusively in `base/cronjob/` and `overlays/<env>/cronjob/`.

**Do not call `argocd.actionRollout` without guarding `config.doDeploy && !syncSkipped`.** If the app was never deployed (cron-only mode or sync was skipped), calling actionRollout will fail with a confusing error.

**Do not add new pipeline modes without updating all three files** (`ConfigParser.groovy`, `generalPipeline.groovy`, `notifier.groovy`). The mode lists in `notifier.groovy` are used to derive `didDeploy`/`didBuild`/`didScan` for embed content and suppress logic.

**Do not use Helm.** This project uses Kustomize exclusively. Kustomize overlays provide the per-env customization.

**Do not call `uploadToDefectDojo`.** It has been removed from `ciPostProcess`. DefectDojo integration was removed.

**Do not create a `full` mode.** Use `scan-build-deploy-all`.

**Do not skip `kustomize build` validation before committing.** The `kustomize build . > rendered.yaml` step in `OverlayUpdater` is the fail-fast guard. Removing it means a malformed patch will silently break ArgoCD sync.

---

## 12. Semantic Release & Commit Patterns

This section is written for new team members doing KT. It explains the versioning automation rationale, how both `createRelease()` paths work, and how to extend the system.

### Why Conventional Commits

The pipeline uses **conventional commits** as the basis for automatic version bumping. The core idea: the format of the commit message determines whether a version is bumped and which kind of bump occurs.

Benefits:
1. **No human error** in assigning version numbers — bump is automatic based on commit type
2. **CI resource savings** — commits with no production impact (`docs:`, `chore:`, etc.) stop the pipeline immediately at Stage 2 with `NOT_BUILT`, avoiding scan/build/deploy costs
3. **Automatic CHANGELOG** — semantic-release generates a CHANGELOG from commit messages
4. **Clarity** — the team immediately understands a commit's impact from its prefix

### Guard Stage Behavior

For non-manual runs, `Stage 2 — Guard: Release-worthy Changes` calls `versioning.hasReleaseWorthyChanges()`.

- **Manual run** (`config.isManualRun == true`): guard is skipped entirely; pipeline continues regardless of commit content
- **Git-triggered run**: `hasReleaseWorthyChanges()` fetches `git log --format='%s%n%b' ${lastTag}..HEAD`, writes it to `commits_since_last_tag.txt`, then runs four grep patterns against that file
  - If **no tags exist** in the repo: returns `true` unconditionally (brand-new repo)
  - If **any pattern matches**: returns `true` → pipeline continues
  - If **no pattern matches**: `currentBuild.result = 'NOT_BUILT'` → pipeline stops

The four grep patterns (exact regex from `vars/versioning.groovy`):

```
Pattern 1: ^(feat|fix|perf|revert)(\([^)]+\))?(!)?:
Pattern 2: ^([a-z]+)(\([^)]+\))?!:
Pattern 3: ^BREAKING CHANGE(S)?:
Pattern 4: (^|[[:space:]])release:[[:space:]]v?[0-9]+\.[0-9]+\.[0-9]+
```

### Commit Type Table with Version Bump Rules

| Commit prefix | Version bump | Triggers pipeline | Example |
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

### Path 1 — customVersion (Step-by-Step)

Engineer passes `customVersion = "2.1.0"` as a Jenkins parameter:

```
1. Validate semver format (x.y.z or x.y.z-suffix)
     └─ Invalid → error("Invalid version format '...'" ) → pipeline FAILED

2. Check if tag v2.1.0 already exists
     git tag -l v2.1.0
     └─ Exists → echo "Tag v2.1.0 already exists. Using existing tag."
                → return "2.1.0" — no new tag, build continues

3. Compare v2.1.0 against latest tag
     sort -V (version sort) to determine order
     └─ 2.1.0 is OLDER than latest tag
          → echo "... building image only, no tag will be created"
          → return "2.1.0" — no new tag, useful for hotfix on old version

4. v2.1.0 is NEWER (or no latest tag exists):
     Show Jenkins input() prompt (timeout: 5 MINUTES):
       "⚠️ About to create a new Git Tag: v2.1.0
        (Current Latest Tag: v2.0.3)
        WARNING: Creating this tag will cause the next Semantic Release
        to bump from v2.1.0."
     └─ User clicks "Proceed (Create Tag)"
          → git tag -a v2.1.0 -m "release: v2.1.0 (manual override)"
          → git push origin v2.1.0
          → return "2.1.0"
     └─ User cancels / timeout expires
          → currentBuild.result = 'ABORTED'
          → error("Pipeline aborted by user (or Timeout) — tag was not created")
```

### Path 2 — Auto Mode (semantic-release, Step-by-Step)

No `customVersion` provided (default flow):

```
1. Fetch and checkout the branch
     git fetch origin $BRANCH_NAME --tags
     git checkout -B $BRANCH_NAME origin/$BRANCH_NAME

2. Run npx semantic-release --ci --branch $BRANCH_NAME
     semantic-release reads release.config.js (generated by ciSetup.groovy)
     Analyses commits since last tag:
       feat: → bump minor
       fix: / perf: / revert: → bump patch
       BREAKING CHANGE / ! → bump major
     On success: updates CHANGELOG, creates annotated tag, pushes tag

3. Read new tag from git
     git describe --tags --abbrev=0
     └─ Tag found → strip "v" prefix → return version string (e.g. "1.3.0")
     └─ No tag found → return "0.0.0" (default fallback)
```

### customVersion Jenkins Input Prompt Behavior

- Timeout: **5 minutes**
- On **Proceed**: annotated tag is created (`git tag -a`) and pushed
- On **Abort** (user clicks Cancel in Jenkins UI): `currentBuild.result = 'ABORTED'` → pipeline stops with ABORTED status
- On **Timeout** (ExceededTimeout): caught by the same `FlowInterruptedException` handler → same ABORTED behaviour
- The input prompt only appears when `customVersion` is **newer than** the current latest tag and the tag does not already exist

### How to Extend — Adding a New Commit Type That Triggers Release

If you want a new commit type (e.g., `hotfix:`) to also trigger the pipeline:

1. Edit `vars/versioning.groovy` `hasReleaseWorthyChanges()` — add `hotfix` to Pattern 1:
   ```groovy
   "grep -E -i -q '^(feat|fix|perf|revert|hotfix)(\\([^)]+\\))?(!)?:' commits_since_last_tag.txt"
   ```
2. Edit `vars/ciSetup.groovy` — add `hotfix` to the semantic-release `commitAnalyzer` rules in `release.config.js` so semantic-release knows what version bump to apply
3. Edit `vars/notifier.groovy` suppress logic — add `hotfix:` to the list of important commit prefixes that trigger the final Discord `discordNotifier` embed (currently `feat:`, `fix:`, `perf:`, `release:`, `hotfix:`, `revert:`)
4. Update the commit type table in `CLAUDE.md`, `LIBRARY_ARCHITECTURE_AND_HANDOFF.md`, and `Pipeline_flowchart.md`
