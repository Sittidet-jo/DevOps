# Jenkinsfile Guide — Jenkins Shared Library

คู่มือการเขียน `Jenkinsfile` สำหรับ library นี้ ครอบคลุมทุก config option พร้อมคำอธิบายว่าแต่ละค่าทำอะไร

---

## สารบัญ

- [Jenkinsfile Guide — Jenkins Shared Library](#jenkinsfile-guide--jenkins-shared-library)
  - [สารบัญ](#สารบัญ)
  - [1. โครงสร้างพื้นฐาน](#1-โครงสร้างพื้นฐาน)
  - [2. Frontend vs Backend — ต่างกันตรงไหน](#2-frontend-vs-backend--ต่างกันตรงไหน)
    - [Config ที่ **ใช้ร่วมกัน** ทั้งคู่](#config-ที่-ใช้ร่วมกัน-ทั้งคู่)
  - [3. config แต่ละ block คืออะไร](#3-config-แต่ละ-block-คืออะไร)
    - [3.1 Root fields](#31-root-fields)
    - [3.2 `ci` — พฤติกรรม pipeline เริ่มต้น](#32-ci--พฤติกรรม-pipeline-เริ่มต้น)
    - [3.3 `gitlab` — ที่มาของ source code และ registry](#33-gitlab--ที่มาของ-source-code-และ-registry)
    - [3.4 `deployment` — spec ของ Pod](#34-deployment--spec-ของ-pod)
      - [Ports](#ports)
      - [Environment variables ใน Pod](#environment-variables-ใน-pod)
      - [Resources](#resources)
      - [Health Probes (ต้องเปิด `kubeHealthCheck: 'Yes'` ด้วย)](#health-probes-ต้องเปิด-kubehealthcheck-yes-ด้วย)
      - [Zero-downtime extras](#zero-downtime-extras)
      - [Log PVC](#log-pvc)
    - [3.5 `build` — ตัวเลือก image build](#35-build--ตัวเลือก-image-build)
    - [3.6 `node` / `python` / `go` — runtime container](#36-node--python--go--runtime-container)
    - [3.7 `hpa` / `vpa` / `keda` — auto scaling](#37-hpa--vpa--keda--auto-scaling)
      - [HPA — Horizontal Pod Autoscaler](#hpa--horizontal-pod-autoscaler)
      - [VPA — Vertical Pod Autoscaler](#vpa--vertical-pod-autoscaler)
      - [KEDA — Kubernetes Event-Driven Autoscaler](#keda--kubernetes-event-driven-autoscaler)
    - [3.8 `rollout` — Canary deployment](#38-rollout--canary-deployment)
    - [3.9 `cronjobs` — Kubernetes CronJob](#39-cronjobs--kubernetes-cronjob)
    - [3.10 `ingress` — Traefik / HAProxy](#310-ingress--traefik--haproxy)
    - [3.11 `reports` — SonarQube report paths](#311-reports--sonarqube-report-paths)
    - [3.12 `credentials` — Jenkins credential IDs](#312-credentials--jenkins-credential-ids)
    - [3.13 `env` — environment variables](#313-env--environment-variables)
    - [3.14 SonarQube fields](#314-sonarqube-fields)
  - [4. Jenkins UI Parameters — override ตอน run manual](#4-jenkins-ui-parameters--override-ตอน-run-manual)
  - [5. pipelineMode — เลือก stage ที่จะรัน](#5-pipelinemode--เลือก-stage-ที่จะรัน)
  - [6. Commit message convention](#6-commit-message-convention)
  - [7. ตัวอย่างครบชุด](#7-ตัวอย่างครบชุด)
    - [7.1 Minimal — Frontend พื้นฐาน](#71-minimal--frontend-พื้นฐาน)
    - [7.2 Standard — Backend + HPA + Ingress](#72-standard--backend--hpa--ingress)
    - [7.3 Full — Canary + KEDA + Ingress + CronJob](#73-full--canary--keda--ingress--cronjob)
  - [Quick Reference](#quick-reference)

---

## 1. โครงสร้างพื้นฐาน

```groovy
@Library('my-devops-library@main-docker') _   // โหลด shared library

def cfg = [
    // ... config ทั้งหมด ...
]

generalPipeline(cfg)   // เรียก pipeline หลัก
```

> **ชื่อไฟล์**: ไฟล์นี้ต้องชื่อ `Jenkinsfile` (ไม่มีนามสกุล) และอยู่ที่ root ของ source repo

---

## 2. Frontend vs Backend — ต่างกันตรงไหน

| ประเด็น | Frontend | Backend / Python | Backend / Go |
|---------|----------|-----------------|--------------|
| `projectType` | `'frontend'` | `'backend'` | `'backend'` |
| `language` | `'javascript'` | `'python'` | `'go'` |
| Build container image | `node:20-alpine` (จาก `node.version`) | `python:3.11-alpine` (จาก `python.version`) | `golang:1.22-alpine` (จาก `go.version`) |
| Install deps | `yarn install` หรือ `npm install` | `pip install -r requirements.txt` | `go mod tidy && go mod download` |
| Run tests | `yarn test` / `npm test` | `pytest` | `go test ./...` |
| Lint | ESLint | ruff | golangci-lint |
| `deployment.envType` | `'none'` (ไม่มี config inject) | `'config.yaml'`, `'.env'`, หรือ `'configMap'` | เหมือน Python |
| `credentials.frontend_env` | ใส่ถ้าต้องการ `.env.production` | ไม่ใช้ | ไม่ใช้ |
| `reports.eslint` | path ของ ESLint JSON report | ไม่ใช้ | ไม่ใช้ |
| `reports.coverage` | `'coverage/lcov.info'` | `'coverage.xml'` | `coverage.out` |

### Config ที่ **ใช้ร่วมกัน** ทั้งคู่

`ci`, `gitlab`, `deployment`, `build`, `hpa/vpa/keda`, `rollout`, `cronjobs`, `ingress`, `credentials`, `env`

---

## 3. config แต่ละ block คืออะไร

### 3.1 Root fields

```groovy
def cfg = [
    projectZoneName : 'My-Zone',          // ชื่อ zone/group — ใช้ใน Discord notification (ไม่ผลต่อ deploy)
    projectName     : 'my-app',           // *** REQUIRED *** ชื่อ app — ใช้เป็น: image name, ArgoCD app name,
                                          //   kustomize app name, SonarQube project key
    language        : 'python',           // 'javascript' | 'python' | 'go'
    projectType     : 'backend',          // 'frontend' | 'backend' — กำหนด build container ที่ใช้
    imageEnv        : 'dev',             // env เริ่มต้นเมื่อ trigger จาก git push (override ได้ที่ Jenkins UI)
]
```

---

### 3.2 `ci` — พฤติกรรม pipeline เริ่มต้น

ค่าทั้งหมดใน `ci` เป็น **default** — ถูก override ได้ผ่าน Jenkins UI ทุก run

```groovy
ci: [
    pipelineMode : 'build-deploy-app',  // ดู section 5 — stage ไหนจะรัน
    forceRebuild : 'No',               // 'Yes' = ปิด Kaniko cache, build ใหม่ทั้งหมด
    deployRegistry: 'gitlab',           // 'gitlab' | 'docker-registry' — registry ปลายทาง
    autoSync     : 'Yes',              // 'Yes' = ArgoCD sync อัตโนมัติ
                                       // 'No'  = หยุดรอ approval ผ่าน Discord ก่อน sync
    deployStrategy: 'default',         // 'default' = rolling update | 'canary' = Argo Rollouts
    kubeHealthCheck: 'No',             // 'Yes' = เปิด readiness/liveness/startup probe ใน Pod spec
    analysis     : 'No',              // 'Yes' = เปิด Argo Rollouts AnalysisTemplate (ต้องการ smoke config)
    autoScaling  : 'keda',            // 'hpa' | 'vpa' | 'keda' — scaling strategy เริ่มต้น
                                       //   prd/prod → default 'hpa', env อื่น → default 'vpa'
    dastScan     : 'No',              // 'Yes' = รัน OWASP ZAP หลัง deploy (ต้องใช้ canary strategy)
    deployCronJobs: 'No',             // *** อย่าตั้งเอง *** — คำนวณจาก pipelineMode อัตโนมัติ
    enableLogPvc : 'No',              // 'Yes' = mount PVC สำหรับเก็บ logs
]
```

> **หมายเหตุ**: `deployCronJobs` ถูก compute จาก `pipelineMode` อัตโนมัติ อย่า set ใน `ci` เอง

---

### 3.3 `gitlab` — ที่มาของ source code และ registry

```groovy
gitlab: [
    baseUrl      : 'https://gitlab.example.com',         // URL หลักของ GitLab (ไม่มี trailing slash)
    registryHost : 'gitlab.example.com:5050',            // Container Registry host:port
    sourcePath   : 'group/my-app',                       // path ของ source repo (ไม่มี .git)
    manifestPath : 'group/my-app',                       // path ของ manifest repo (มักเหมือน sourcePath)
    sourceBranch : 'main',                               // branch ที่ pipeline รับ trigger จาก git push
]
```

**image ที่ได้**: `gitlab.registryHost/gitlab.sourcePath/<deployEnv>:<version>`  
เช่น `gitlab.example.com:5050/group/my-app/dev:1.2.3`

---

### 3.4 `deployment` — spec ของ Pod

#### Ports

```groovy
deployment: [
    namespace       : 'default',   // Kubernetes namespace ที่ deploy
    containerPort   : 3000,        // port ที่ app ฟังอยู่ภายใน container
    targetPort      : 3000,        // port ที่ Service ส่งต่อเข้า container (ปกติเท่ากับ containerPort)
    nodePort        : 30000,       // NodePort ของ Service (0 = ไม่เปิด NodePort)
    imagePullSecret : 'my-secret', // ชื่อ Kubernetes Secret สำหรับ pull image
]
```

#### Environment variables ใน Pod

```groovy
deployment: [
    envType     : 'none',   // วิธีที่ app รับ config:
                            //   'none'      — ไม่มี config inject (frontend ทั่วไป)
                            //   '.env'      — inject ผ่าน Secret (secretRef)
                            //   'configMap' — inject ผ่าน ConfigMap (configMapRef)
                            //   'config.yaml' — mount file ผ่าน Secret volume

    // ใช้เมื่อ envType = 'config.yaml'
    secretName  : 'my-app-secret',              // ชื่อ Kubernetes Secret ที่มี config file
    volumeMounts: [
        [ name: 'config-volume', mountPath: '/app/config.yaml', subPath: 'config.yaml' ]
    ],

    // ใช้เมื่อ envType = '.env' หรือ 'configMap'
    configMapName: 'my-app-config',   // ชื่อ ConfigMap หรือ Secret ที่ inject เป็น envFrom

    // inject env vars เพิ่มเติมจาก ConfigMap/Secret หลายตัว
    extraEnvFrom: [
        [ configMapRef: 'shared-config' ],
        [ secretRef   : 'my-app-secret' ],
    ],

    // env vars แบบ hardcode ใน Pod spec (ใช้สำหรับค่าที่ไม่ sensitive)
    env: [
        PORT    : '3000',
        HOSTNAME: '0.0.0.0',
        NODE_ENV: 'production',
    ],
]
```

#### Resources

```groovy
deployment: [
    cpuRequest : '200m',    // CPU ขั้นต่ำที่ reserve ไว้ให้ Pod
    cpuLimit   : '500m',    // CPU สูงสุดที่ Pod ใช้ได้
    memRequest : '256Mi',   // RAM ขั้นต่ำที่ reserve ไว้ให้ Pod
    memLimit   : '512Mi',   // RAM สูงสุดที่ Pod ใช้ได้
]
```

#### Health Probes (ต้องเปิด `kubeHealthCheck: 'Yes'` ด้วย)

```groovy
deployment: [
    startupProbe: [
        path            : '/health',  // HTTP GET path
        port            : 3000,       // port (หรือ '{containerPort}' เพื่อใช้ containerPort อัตโนมัติ)
        failureThreshold: 30,         // พยายามกี่ครั้งก่อนถือว่า fail (30 × 10s = 5 นาที)
        periodSeconds   : 10,
        timeoutSeconds  : 5,
    ],
    readinessProbe: [
        path               : '/health',
        port               : 3000,
        initialDelaySeconds: 5,       // รอกี่วินาทีก่อนเริ่ม probe ครั้งแรก
        periodSeconds      : 5,
        timeoutSeconds     : 5,
    ],
    livenessProbe: [
        path               : '/health',
        port               : 3000,
        initialDelaySeconds: 30,
        periodSeconds      : 10,
        timeoutSeconds     : 5,
    ],
]
```

> **เมื่อ `kubeHealthCheck: 'No'`** (default): probe ทั้งหมดถูก ignore — Pod รับ traffic ทันทีที่ start

#### Zero-downtime extras

```groovy
deployment: [
    terminationGracePeriodSeconds: 60,   // รอให้ app graceful shutdown กี่วินาที (default: 60)
    preStopSleep                : 15,    // sleep ก่อน SIGTERM กี่วินาที เพื่อให้ LB drain traffic (default: 15)
]
```

#### Log PVC

```groovy
deployment: [
    logPvc: [
        enabled     : true,             // ต้องใช้ร่วมกับ enableLogPvc: 'Yes' ใน ci block
        storage     : '10Gi',
        storageClass: 'longhorn',
        accessMode  : 'ReadWriteMany',
        mountPath   : '/app/logs',      // shorthand เมื่อมี mount เดียว
        // หรือ multiple mounts:
        mounts: [
            [ mountPath: '/app/logs' ],
            [ mountPath: '/app/audit', subPath: 'audit' ],
        ],
    ],
]
```

---

### 3.5 `build` — ตัวเลือก image build

```groovy
build: [
    sourceCodePath : '.',      // path ของ source code (context สำหรับ Kaniko)
    dockerfilePath : '.',      // path ของ Dockerfile
    buildMemory    : '4g',     // memory limit ของ Kaniko container (e.g. '4g', '8Gi')
    nodeOptions    : '--max-old-space-size=3072',  // NODE_OPTIONS สำหรับ build container (frontend)
    nextMaxWorkers : '2',      // NEXT_MAX_WORKERS สำหรับ Next.js build
]
```

---

### 3.6 `node` / `python` / `go` — runtime container

กำหนด Docker image ที่ใช้เป็น build/test container

```groovy
// Frontend — Node.js
node: [
    version: 'node:20-alpine',     // Docker image สำหรับ install deps และรัน test
]

// Backend — Python
python: [
    version       : 'python:3.11-alpine',
    requirements  : 'requirements.txt',        // ไฟล์ dependencies
    unitTestCmd   : 'pytest --junitxml=test-report.xml --cov=. --cov-report=xml:coverage.xml',
    lintCmd       : 'flake8 . --count --show-source',
    depScanCmd    : 'pip-audit -r requirements.txt -f json > pip-audit.json',
]

// Backend — Go
go: [
    version: 'golang:1.22-alpine',
]
```

---

### 3.7 `hpa` / `vpa` / `keda` — auto scaling

เลือกใช้ **อันเดียว** ตาม `ci.autoScaling` (หรือ `scalingStrategy` ใน Jenkins UI)

#### HPA — Horizontal Pod Autoscaler

```groovy
hpa: [
    minReplicas: 2,
    maxReplicas: 10,
    cpuPercent : 75,   // scale up เมื่อ CPU เฉลี่ยเกิน 75%
    memPercent : 75,   // scale up เมื่อ Memory เฉลี่ยเกิน 75%
]
```

#### VPA — Vertical Pod Autoscaler

```groovy
vpa: [
    mode: 'Auto',   // 'Auto' | 'Off' | 'Initial' | 'Recreate'
                    // 'Auto' = ปรับ CPU/Memory request อัตโนมัติ (อาจ restart Pod)
                    // 'Off'  = แนะนำค่าเฉยๆ ไม่ปรับจริง
]
```

> env ที่ไม่ใช่ prd/prod: default เป็น VPA — ใช้สำหรับ size Pod ใน non-production

#### KEDA — Kubernetes Event-Driven Autoscaler

```groovy
keda: [
    minReplicas    : 2,
    maxReplicas    : 10,
    pollingInterval: 30,    // ตรวจ metric ทุกกี่วินาที
    cooldownPeriod : 300,   // รอกี่วินาทีก่อน scale down หลัง metric ลดลง

    // HPA behavior (KEDA ใช้ HPA ภายใต้ — optional)
    advanced: [
        horizontalPodAutoscalerConfig: [
            behavior: [
                scaleUp: [
                    stabilizationWindowSeconds: 0,
                    policies: [ [type: 'Pods', value: 2, periodSeconds: 60] ]
                ],
                scaleDown: [
                    stabilizationWindowSeconds: 300,
                    policies: [ [type: 'Pods', value: 1, periodSeconds: 60] ]
                ]
            ]
        ]
    ],

    triggers: [
        // CPU
        [ type: 'cpu', metricType: 'Utilization', metadata: [ value: '75' ] ],
        // Memory
        [ type: 'memory', metricType: 'Utilization', metadata: [ value: '75' ] ],
        // Prometheus metric
        [
            type: 'prometheus',
            metadata: [
                serverAddress: 'http://prometheus:9090',
                query        : 'sum(rate(http_requests_total{app="my-app"}[2m]))',
                threshold    : '50',
            ]
        ],
        // RabbitMQ queue depth
        [
            type: 'rabbitmq',
            metadata: [
                host      : 'amqp://rabbitmq:5672',
                queueName : 'my-queue',
                queueLength: '20',
            ]
        ],
    ],
]
```

---

### 3.8 `rollout` — Canary deployment

ใช้เมื่อ `ci.deployStrategy: 'canary'` — สร้าง Argo Rollouts resource แทน Deployment

```groovy
rollout: [
    enabled             : true,
    autoPromotionEnabled: false,   // false = ต้อง promote เอง | true = promote อัตโนมัติ

    // ขั้นตอน canary (ตามลำดับ)
    steps: [
        [ setWeight: 25 ],                            // ส่ง 25% traffic ไป canary
        [ pause: [ duration: '15s' ] ],              // รอ 15 วินาที
        [ analysis: 'my-app-analysis-prometheus' ],  // รัน AnalysisTemplate (ต้องการ analysis: 'Yes')
        [ setWeight: 50 ],
        [ analysis: ['curl-check', 'prom-check'] ],  // รัน analysis หลายตัว
        [ pause: [:] ],                              // รอ manual promote (ไม่มี duration)
        [ setWeight: 100 ],
    ],

    // Smoke test (Newman) — รันผ่าน Argo Rollouts AnalysisTemplate
    smoke: [
        secretName  : 'test-api-secret',    // Kubernetes Secret ที่มี API credentials
        paths: [
            'GET|/api/health',
            'GET|/api/products',
            'POST|/api/search|{"keyword":"test"}|1',   // method|path|body|expectedStatus
        ],
        timeout     : '10',   // HTTP timeout (วินาที)
        count       : 3,      // รัน test กี่ครั้ง
        interval    : '5s',   // ช่วงห่างระหว่าง retry
        failureLimit: 1,      // ยอมให้ fail ได้กี่ครั้งก่อนถือว่า analysis fail
    ],

    // Prometheus health check per weight step
    promHealth: [
        window      : '5m',    // ดู metric ช่วงเวลา 5 นาที
        interval    : '30s',
        count       : 4,
        failureLimit: 1,
    ],

    // Override promHealth window ตาม weight step
    promHealthPerWeight: [
        '25': [ window: '2m' ],
        '50': [ window: '5m' ],
    ],

    // AnalysisRun history
    analysis: [
        successfulRunHistoryLimit  : 1,
        unsuccessfulRunHistoryLimit: 1,
    ],
]
```

> **หมายเหตุ**: `[ pause: [:] ]` = หยุดรอ manual `argocd app promote` หรือกด Discord button  
> `[ pause: [duration: 'Xm'] ]` = รอ X นาทีแล้วไปต่ออัตโนมัติ

---

### 3.9 `cronjobs` — Kubernetes CronJob

```groovy
cronjobs: [
    [
        name    : 'cleanup-task',          // ชื่อ job (ถ้าไม่ขึ้นต้นด้วย projectName จะเติมให้อัตโนมัติ)
        schedule: '0 2 * * *',             // cron expression (ทุกวันตี 2)
        command : ['python', 'cleanup.py'], // command ที่รัน — List หรือ String
        env     : [ TASK_MODE: 'full' ],   // env vars เฉพาะของ cronjob นี้ (merge กับ deployment.env)
    ],
    [
        name    : 'sync-data',
        schedule: '*/15 * * * *',
        command : 'python sync.py',         // String ก็ได้
    ],
]
```

CronJob ทุกตัวใช้ image เดียวกับ app หลัก — deploy ด้วย pipelineMode ที่มี `cronjob` suffix

---

### 3.10 `ingress` — Traefik / HAProxy

```groovy
ingress: [
    enabled   : true,
    controller: 'traefik',    // 'traefik' | 'haproxy' | ชื่อ ingress class อื่นๆ เช่น 'nginx'

    // Hostname — เลือกวิธีใดวิธีหนึ่ง
    hosts: [                  // แนะนำ: กำหนดแยกต่อ env
        dev: 'myapp-dev.internal.local',
        uat: 'myapp-uat.example.com',
        prd: 'myapp.example.com',
    ],
    host: 'myapp.example.com',  // fallback เมื่อ hosts map ไม่มี key ตรงกับ deployEnv

    // Path rules
    path    : '/',              // path เดียว (shorthand)
    paths   : ['/', '/api'],    // หลาย path — ทุก path ใช้ pathType เดียวกัน
    paths   : [                 // per-path pathType (advanced)
        [ path: '/',         pathType: 'Prefix' ],
        [ path: '/api/ping', pathType: 'Exact' ],    // Exact = ตรงทั้ง path
        [ path: '/static',   pathType: 'Prefix', priority: 10 ],  // priority: Traefik เท่านั้น
    ],
    pathType: 'Prefix',         // default pathType (Prefix | Exact | ImplementationSpecific)

    // TLS
    tls: [
        enabled     : true,
        secretName  : 'myapp-tls',           // HAProxy: K8s TLS Secret | Traefik: manual cert
        certResolver: 'letsencrypt',          // Traefik ACME resolver (แทนที่ secretName ได้)
        options     : 'default@kubernetescrd', // Traefik TLSOption — string หรือ [name:, namespace:]
    ],

    // Traefik-specific
    entryPoints: ['websecure'],              // default: ['web','websecure'] หรือ ['websecure'] ถ้า TLS on
    middlewares: [                           // Traefik Middleware ที่แนบกับ route
        'default-headers@kubernetescrd',     // string format
        [ name: 'rate-limit', namespace: 'default' ],  // map format
    ],

    // HAProxy / generic — annotations เพิ่มเติม
    annotations: [
        'haproxy.org/timeout-connect': '5s',
        'haproxy.org/timeout-server' : '60s',
        'haproxy.org/load-balance'   : 'roundrobin',
    ],
]
```

**HTTP only (ไม่มี TLS)**:
```groovy
ingress: [
    enabled    : true,
    controller : 'traefik',
    hosts      : [dev: 'myapp-dev.local'],
    tls        : [ enabled: false ],   // หรือ ไม่ต้องใส่ tls key เลย
    entryPoints: ['web'],
]
```

> **หมายเหตุ**: ingress เขียนลง overlay ต่อ env เสมอ — ไม่ได้อยู่ใน base  
> Canary/Rollout: ingress ชี้ไปที่ stable service เสมอ (traffic split ควบคุมโดย Argo Rollouts)

---

### 3.11 `reports` — SonarQube report paths

บอก path ของ report file ที่ pipeline จะ upload ให้ SonarQube วิเคราะห์

```groovy
reports: [
    coverage: 'coverage.xml',        // coverage report (Cobertura XML สำหรับ Python/Go, lcov สำหรับ JS)
    test    : 'test-report.xml',     // JUnit test result
    lint    : 'flake8.log',          // lint output (Python)
    eslint  : 'eslint-report.json',  // ESLint JSON report (Frontend)
]
```

---

### 3.12 `credentials` — Jenkins credential IDs

ชื่อ ID ของ credentials ที่ต้องสร้างใน Jenkins ก่อน (Admin > Credentials)

```groovy
credentials: [
    gitlab      : 'GITLAB_CREDENTIALS',     // Username+Password สำหรับ git clone และ push manifest
    gitlab_text : 'GITLAB_PAT_CREDENTIALS', // Personal Access Token สำหรับ semantic-release
    scm         : 'GITLAB_CREDENTIALS',     // credential สำหรับ SCM webhook
    argocd      : 'ARGOCD_CREDENTIALS',     // Username+Password สำหรับ ArgoCD CLI
    discord     : 'DISCORD_WEBHOOK_URL',    // Secret text — Discord webhook URL
    frontend_env: 'FRONTEND_ENV',           // Secret file — .env.production สำหรับ frontend build
]
```

> ถ้าไม่ใส่ field ใด ค่า default จาก `CredentialConstants.groovy` จะถูกใช้แทน

---

### 3.13 `env` — environment variables

Set environment variables บน Jenkins build environment — ค่าจาก Jenkins global env vars

```groovy
env: [
    IMAGE_REGISTRY     : env.IMAGE_REGISTRY,       // URL ของ internal registry
    JENKINS_HOST_URL   : env.JENKINS_HOST_URL,     // URL ของ Jenkins (ใช้ใน SonarQube webhook)
    SONAR_HOST_URL     : env.SONAR_HOST_URL,       // URL ของ SonarQube server
    ARGOCD_HOST_URL    : env.ARGOCD_HOST_URL,      // URL ของ ArgoCD server
    PROMETHEUS_HOST_URL: env.PROMETHEUS_HOST_URL,  // URL ของ Prometheus (ใช้ใน analysis template)
    GITLAB_REGISTRY_HOST: env.GITLAB_REGISTRY_HOST, // host:port ของ GitLab registry
]
```

---

### 3.14 SonarQube fields

```groovy
sonarUserTokenCredentialId : 'SONAR_USER_TOKEN',  // Jenkins credential ID สำหรับ SonarQube user token
sonarTokenId               : 'SONAR_TOKEN_ENV',   // credential ID (token แบบ env var)
coverageReportPath         : 'coverage.xml',      // path ของ coverage XML (บอก SonarQube)
sourcesPath                : 'src',               // root ของ source code สำหรับ scan
testsPath                  : 'tests',             // root ของ test files
trivyCriticalThreshold     : 0,                   // critical vuln สูงสุดที่ยอมรับได้ (0 = ไม่ยอมรับเลย)
trivyHighThreshold         : 5,                   // high vuln สูงสุดที่ยอมรับได้
trivyIgnoreUnfixed         : true,                // true = ข้าม vuln ที่ยังไม่มี patch
```

---

## 4. Jenkins UI Parameters — override ตอน run manual

เมื่อ click **"Build with Parameters"** ใน Jenkins:

| Parameter | ค่าที่เลือกได้ | ผล |
|-----------|--------------|-----|
| `pipelineMode` | Default, scan-only, build-deploy-app, ... | override `ci.pipelineMode` |
| `deployENV` | Default, test, dev, poc, uat, prd | กำหนด environment ที่ deploy |
| `customVersion` | `1.2.3` หรือว่าง | กำหนด image tag ที่จะ build/deploy |
| `forceRebuild` | Default, Yes, No | Yes = ปิด Kaniko cache |
| `autoSync` | Default, Yes, No | Yes = sync ArgoCD ทันที |
| `deployStrategy` | Default, default, canary | override strategy |
| `scalingStrategy` | Default, hpa, vpa, keda | override scaling |
| `kubeHealthCheck` | Default, Yes, No | เปิด/ปิด probe |
| `analysis` | Default, Yes, No | เปิด/ปิด Rollout analysis |
| `dastScan` | Default, Yes, No | เปิด/ปิด OWASP ZAP |
| `enableLogPvc` | Default, Yes, No | เปิด/ปิด Log PVC |

> `Default` = ใช้ค่าจาก Jenkinsfile config

---

## 5. pipelineMode — เลือก stage ที่จะรัน

| mode | Scan (SAST) | Build image | Deploy app | Deploy cronjob |
|------|:-----------:|:-----------:|:----------:|:--------------:|
| `scan-only` | ✅ | | | |
| `scan-build` | ✅ | ✅ | | |
| `scan-build-deploy-app` | ✅ | ✅ | ✅ | |
| `scan-build-deploy-all` | ✅ | ✅ | ✅ | ✅ |
| `scan-build-deploy-cronjob` | ✅ | ✅ | | ✅ |
| `build-only` | | ✅ | | |
| `build-deploy-app` | | ✅ | ✅ | |
| `build-deploy-all` | | ✅ | ✅ | ✅ |
| `build-deploy-cronjob` | | ✅ | | ✅ |
| `deploy-app` | | | ✅ | |
| `deploy-all` | | | ✅ | ✅ |
| `deploy-cronjob` | | | | ✅ |

**Scan = SAST** ประกอบด้วย: Gitleaks, Trivy FS, SonarQube Quality Gate, Unit Test, Lint

---

## 6. Commit message convention

Pipeline ตรวจ commit message ก่อน — ถ้าไม่ใช่ release-worthy จะ **skip ทุก stage** (NOT_BUILT)

| Prefix | ผล | Version bump |
|--------|-----|-------------|
| `feat:` | ✅ รัน pipeline | minor (1.x.0) |
| `fix:` | ✅ รัน pipeline | patch (1.0.x) |
| `perf:` | ✅ รัน pipeline | patch |
| `revert:` | ✅ รัน pipeline | patch |
| `feat!:` / `fix!:` | ✅ รัน pipeline | major (x.0.0) |
| `BREAKING CHANGE:` (ใน body) | ✅ รัน pipeline | major |
| `docs:` | ❌ NOT_BUILT | - |
| `chore:` | ❌ NOT_BUILT | - |
| `style:` | ❌ NOT_BUILT | - |
| `test:` | ❌ NOT_BUILT | - |
| `refactor:` | ❌ NOT_BUILT | - |
| `ci:` | ❌ NOT_BUILT | - |
| `[skip ci]` | ❌ NOT_BUILT | - |

> **Manual run** (click Build with Parameters): guard ถูก skip เสมอ — ไม่ตรวจ commit message

---

## 7. ตัวอย่างครบชุด

### 7.1 Minimal — Frontend พื้นฐาน

สำหรับ Frontend ที่ต้องการแค่ build + deploy โดยไม่มี security scan

```groovy
@Library('my-devops-library@main-docker') _

generalPipeline([
    projectName : 'web-portal',
    language    : 'javascript',
    projectType : 'frontend',
    imageEnv    : 'dev',

    ci: [
        pipelineMode : 'build-deploy-app',
        autoSync     : 'Yes',
        deployStrategy: 'default',
        autoScaling  : 'vpa',
    ],

    gitlab: [
        baseUrl     : 'https://gitlab.example.com',
        registryHost: 'gitlab.example.com:5050',
        sourcePath  : 'apps/web-portal',
        manifestPath: 'apps/web-portal',
        sourceBranch: 'main',
    ],

    deployment: [
        namespace      : 'default',
        containerPort  : 3000,
        targetPort     : 3000,
        imagePullSecret: 'gitlab-registry-secret',
        envType        : 'none',
        cpuRequest     : '250m',
        cpuLimit       : '500m',
        memRequest     : '512Mi',
        memLimit       : '1Gi',
        env: [ PORT: '3000', HOSTNAME: '0.0.0.0' ],
    ],

    node: [ version: 'node:20-alpine' ],
    build: [ dockerfilePath: '.', buildMemory: '4g' ],

    credentials: [
        gitlab    : 'GITLAB_CREDENTIALS',
        gitlab_text: 'GITLAB_PAT_CREDENTIALS',
        argocd    : 'ARGOCD_CREDENTIALS',
    ],

    env: [
        SONAR_HOST_URL  : env.SONAR_HOST_URL,
        ARGOCD_HOST_URL : env.ARGOCD_HOST_URL,
        JENKINS_HOST_URL: env.JENKINS_HOST_URL,
    ],
])
```

---

### 7.2 Standard — Backend + HPA + Ingress

Backend Python ที่มี SAST scan, HPA, Traefik ingress พร้อม TLS

```groovy
@Library('my-devops-library@main-docker') _

def appName = 'payment-service'

generalPipeline([
    projectName : appName,
    language    : 'python',
    projectType : 'backend',
    imageEnv    : 'dev',

    ci: [
        pipelineMode  : 'scan-build-deploy-app',
        autoSync      : 'Yes',
        deployStrategy: 'default',
        autoScaling   : 'hpa',
        kubeHealthCheck: 'Yes',
    ],

    gitlab: [
        baseUrl     : 'https://gitlab.example.com',
        registryHost: 'gitlab.example.com:5050',
        sourcePath  : 'backend/payment-service',
        manifestPath: 'backend/payment-service',
        sourceBranch: 'main',
    ],

    deployment: [
        namespace      : 'payment',
        containerPort  : 8080,
        targetPort     : 8080,
        imagePullSecret: 'gitlab-registry-secret',
        envType        : 'configMap',
        configMapName  : 'payment-service-config',
        cpuRequest     : '200m',
        cpuLimit       : '1000m',
        memRequest     : '256Mi',
        memLimit       : '1Gi',
        startupProbe: [
            path: '/health', port: 8080,
            failureThreshold: 30, periodSeconds: 10, timeoutSeconds: 5,
        ],
        readinessProbe: [
            path: '/health', port: 8080,
            initialDelaySeconds: 5, periodSeconds: 5, timeoutSeconds: 5,
        ],
        livenessProbe: [
            path: '/health', port: 8080,
            initialDelaySeconds: 30, periodSeconds: 10, timeoutSeconds: 5,
        ],
    ],

    hpa: [
        minReplicas: 2,
        maxReplicas: 10,
        cpuPercent : 70,
        memPercent : 80,
    ],

    ingress: [
        enabled    : true,
        controller : 'traefik',
        hosts: [
            dev: 'payment-dev.internal.example.com',
            uat: 'payment-uat.example.com',
            prd: 'payment.example.com',
        ],
        tls: [
            enabled     : true,
            certResolver: 'letsencrypt',
        ],
        entryPoints: ['websecure'],
        middlewares: ['default-headers@kubernetescrd'],
        paths: [
            [ path: '/',    pathType: 'Prefix' ],
            [ path: '/api', pathType: 'Prefix' ],
        ],
    ],

    python: [
        version     : 'python:3.11-alpine',
        requirements: 'requirements.txt',
        unitTestCmd : 'pytest --junitxml=test-report.xml --cov=. --cov-report=xml:coverage.xml',
    ],

    build: [ dockerfilePath: '.', buildMemory: '4g' ],

    reports: [
        coverage: 'coverage.xml',
        test    : 'test-report.xml',
    ],

    sonarUserTokenCredentialId: 'SONAR_USER_TOKEN',
    sonarTokenId              : 'SONAR_TOKEN_ENV',
    coverageReportPath        : 'coverage.xml',
    sourcesPath               : 'src',
    testsPath                 : 'tests',

    credentials: [
        gitlab    : 'GITLAB_CREDENTIALS',
        gitlab_text: 'GITLAB_PAT_CREDENTIALS',
        argocd    : 'ARGOCD_CREDENTIALS',
        discord   : 'DISCORD_WEBHOOK_URL',
    ],

    env: [
        SONAR_HOST_URL      : env.SONAR_HOST_URL,
        ARGOCD_HOST_URL     : env.ARGOCD_HOST_URL,
        JENKINS_HOST_URL    : env.JENKINS_HOST_URL,
        PROMETHEUS_HOST_URL : env.PROMETHEUS_HOST_URL,
    ],
])
```

---

### 7.3 Full — Canary + KEDA + Ingress + CronJob

Backend ที่เปิดทุก feature: SAST+DAST scan, canary deploy, KEDA, HAProxy ingress, cronjob

```groovy
@Library('my-devops-library@main-docker') _

def appName         = 'order-service'
def prometheusUrl   = env.PROMETHEUS_HOST_URL

generalPipeline([
    projectName    : appName,
    language       : 'python',
    projectType    : 'backend',
    imageEnv       : 'dev',

    ci: [
        pipelineMode  : 'scan-build-deploy-all',
        autoSync      : 'No',          // ต้อง approve ผ่าน Discord ก่อน sync
        deployStrategy: 'canary',
        autoScaling   : 'keda',
        kubeHealthCheck: 'Yes',
        analysis      : 'Yes',
        dastScan      : 'Yes',
        enableLogPvc  : 'Yes',
    ],

    gitlab: [
        baseUrl     : 'https://gitlab.example.com',
        registryHost: 'gitlab.example.com:5050',
        sourcePath  : 'backend/order-service',
        manifestPath: 'backend/order-service',
        sourceBranch: 'main',
    ],

    deployment: [
        namespace      : 'orders',
        containerPort  : 8000,
        targetPort     : 8000,
        imagePullSecret: 'gitlab-registry-secret',
        envType        : 'config.yaml',
        secretName     : 'order-service-secret',
        volumeMounts: [
            [ name: 'config-volume', mountPath: '/app/config.yaml', subPath: 'config.yaml' ],
        ],
        cpuRequest : '500m',
        cpuLimit   : '2000m',
        memRequest : '512Mi',
        memLimit   : '2Gi',
        terminationGracePeriodSeconds: 90,
        preStopSleep: 20,
        startupProbe: [
            path: '/health', port: 8000,
            failureThreshold: 30, periodSeconds: 10, timeoutSeconds: 5,
        ],
        readinessProbe: [
            path: '/health', port: 8000,
            initialDelaySeconds: 5, periodSeconds: 5, timeoutSeconds: 3,
        ],
        livenessProbe: [
            path: '/health', port: 8000,
            initialDelaySeconds: 30, periodSeconds: 10, timeoutSeconds: 5,
        ],
        logPvc: [
            enabled     : true,
            storage     : '20Gi',
            storageClass: 'longhorn',
            accessMode  : 'ReadWriteMany',
            mounts: [
                [ mountPath: '/app/logs' ],
                [ mountPath: '/app/audit', subPath: 'audit' ],
            ],
        ],
    ],

    keda: [
        minReplicas    : 3,
        maxReplicas    : 20,
        pollingInterval: 30,
        cooldownPeriod : 300,
        advanced: [
            horizontalPodAutoscalerConfig: [
                behavior: [
                    scaleUp  : [ stabilizationWindowSeconds: 0,   policies: [ [type: 'Pods', value: 3, periodSeconds: 60] ] ],
                    scaleDown: [ stabilizationWindowSeconds: 300, policies: [ [type: 'Pods', value: 1, periodSeconds: 60] ] ],
                ]
            ]
        ],
        triggers: [
            [ type: 'cpu',    metricType: 'Utilization', metadata: [ value: '70' ] ],
            [ type: 'memory', metricType: 'Utilization', metadata: [ value: '80' ] ],
            [ type: 'prometheus', metadata: [
                serverAddress: prometheusUrl,
                query        : "sum(rate(http_requests_total{app=\"${appName}\"}[2m]))",
                threshold    : '100',
            ]],
        ],
    ],

    rollout: [
        enabled             : true,
        autoPromotionEnabled: false,
        steps: [
            [ setWeight: 20 ],
            [ pause: [ duration: '30s' ] ],
            [ analysis: "${appName}-analysis-prometheus" ],
            [ setWeight: 50 ],
            [ pause: [:] ],     // รอ manual approve ผ่าน Discord
            [ setWeight: 100 ],
        ],
        smoke: [
            secretName  : 'order-api-test-secret',
            paths: [
                'GET|/health',
                'GET|/api/orders',
                'POST|/api/orders|{"product_id":"test","qty":1}|201',
            ],
            timeout     : '10',
            count       : 3,
            interval    : '5s',
            failureLimit: 1,
        ],
        promHealth: [ window: '5m', interval: '30s', count: 4, failureLimit: 1 ],
        promHealthPerWeight: [
            '20': [ window: '2m' ],
            '50': [ window: '5m' ],
        ],
        analysis: [ successfulRunHistoryLimit: 1, unsuccessfulRunHistoryLimit: 1 ],
    ],

    cronjobs: [
        [
            name    : 'cleanup-expired-orders',
            schedule: '0 1 * * *',
            command : ['python', 'scripts/cleanup.py'],
            env     : [ CLEANUP_MODE: 'expired' ],
        ],
        [
            name    : 'sync-inventory',
            schedule: '*/30 * * * *',
            command : ['python', 'scripts/sync_inventory.py'],
        ],
    ],

    ingress: [
        enabled    : true,
        controller : 'haproxy',
        hosts: [
            dev: 'orders-dev.internal.example.com',
            uat: 'orders-uat.example.com',
            prd: 'orders.example.com',
        ],
        paths: [
            [ path: '/',    pathType: 'Prefix' ],
            [ path: '/api', pathType: 'Prefix' ],
        ],
        tls: [
            enabled   : true,
            secretName: 'order-service-tls',
        ],
        annotations: [
            'haproxy.org/timeout-connect': '5s',
            'haproxy.org/timeout-server' : '60s',
            'haproxy.org/load-balance'   : 'roundrobin',
        ],
    ],

    python: [
        version     : 'python:3.11-alpine',
        requirements: 'requirements.txt',
        unitTestCmd : 'pytest --junitxml=test-report.xml --cov=. --cov-report=xml:coverage.xml',
    ],

    build: [ dockerfilePath: '.', buildMemory: '6g' ],

    reports: [
        coverage: 'coverage.xml',
        test    : 'test-report.xml',
    ],

    sonarUserTokenCredentialId: 'SONAR_USER_TOKEN',
    sonarTokenId              : 'SONAR_TOKEN_ENV',
    coverageReportPath        : 'coverage.xml',
    sourcesPath               : 'src',
    testsPath                 : 'tests',
    trivyCriticalThreshold    : 0,
    trivyHighThreshold        : 10,
    trivyIgnoreUnfixed        : true,

    credentials: [
        gitlab    : 'GITLAB_CREDENTIALS',
        gitlab_text: 'GITLAB_PAT_CREDENTIALS',
        argocd    : 'ARGOCD_CREDENTIALS',
        discord   : 'DISCORD_WEBHOOK_URL',
    ],

    env: [
        SONAR_HOST_URL      : env.SONAR_HOST_URL,
        ARGOCD_HOST_URL     : env.ARGOCD_HOST_URL,
        JENKINS_HOST_URL    : env.JENKINS_HOST_URL,
        PROMETHEUS_HOST_URL : prometheusUrl,
        GITLAB_REGISTRY_HOST: env.GITLAB_REGISTRY_HOST,
    ],
])
```

---

## Quick Reference

```
projectName + deployEnv กำหนด:
  ArgoCD app name  → <projectName>-app-<deployEnv>
  Image tag        → <gitlab.registryHost>/<gitlab.sourcePath>/<deployEnv>:<version>
  Manifest branch  → <projectName>-manifest
  SonarQube key    → <projectName>-<deployEnv>
  Kustomize ns suffix → -<deployEnv> (ทุก resource)

envType เลือก:
  'none'       → ไม่มี config inject (frontend)
  '.env'       → secretRef (inject ทั้งไฟล์)
  'configMap'  → configMapRef หรือ secretRef (inject ทั้ง map)
  'config.yaml'→ Secret volume mount (inject เป็นไฟล์)

autoScaling เลือก:
  'vpa'  → non-prd/prod, ปรับ resource request อัตโนมัติ
  'hpa'  → prd/prod, scale replicas ตาม CPU/Memory
  'keda' → ทุก env, scale ตาม custom metric (Prometheus, RabbitMQ, ฯลฯ)
```
