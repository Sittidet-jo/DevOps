/*backend-sample-app*/
/* groovylint-disable-next-line UnusedVariable */
@Library('my-devops-library@main-docker') _

def projectZoneName = 'Project-Zone-Name'
def appName = 'backend-sample-app'
def prometheusHostUrl = env.PROMETHEUS_HOST_URL

def cfg = [
  projectZoneName : projectZoneName,
  projectName : appName,
  language    : 'python',
  projectType : 'backend',
  imageEnv    : 'dev',

  ci: [
    pipelineMode: 'full',
    forceRebuild: 'Yes',
    deployRegistry: 'gitlab',
    autoSync: 'No',
    deployStrategy: 'canary',
    kubeHealthCheck: 'No',
    analysis: 'No',
    autoScaling: 'keda',
    dastScan: 'No',
    deployCronJobs: 'No',
    enableLogPvc: 'No'
  ],

  gitlab: [
    baseUrl      : 'https://skywalker.inet.co.th',
    registryHost : 'skywalker.inet.co.th:5050',
    sourcePath   : 'apps/backend-sample-app',
    manifestPath : 'apps/backend-sample-app',
    sourceBranch : 'main'
  ],

  deployment: [
    namespace       : 'default',
    containerPort   : 30005,
    targetPort      : 30005,
    nodePort        : 30010,
    imagePullSecret : 'image-pull-registry-secret-name',
    envType       : 'config.yaml', // env, configMap
    secretName    : 'backend-sample-app-secret',
    // configMapName : 'config-map-backend-sample-app',
    volumeMounts  : [
      [ name: 'config-volume', mountPath: '/app/config.yaml', subPath: 'config.yaml' ]
    // [ name: 'config-volume', mountPath: '/app/logging.yaml', subPath: 'logging.yaml' ]
    ],
    extraEnvFrom  : [
    // [ configMapRef: 'config-map-backend-sample-app' ],
    // [ secretRef   : 'backend-sample-app-secret' ]
    ],
        logPvc: [
        storage     : '2Gi',
        storageClass: 'longhorn',
        accessMode  : 'ReadWriteMany',
        mounts: [
            [ mountPath: '/app/logs_even',    subPath: 'logs'    ],
            // [ mountPath: '/app/uploads', subPath: 'uploads' ],
        ],
    ],
    cpuRequest      : '200m',
    cpuLimit        : '500m',
    memRequest      : '256Mi',
    memLimit        : '512Mi',
    startupProbe: [
      path: '/',
      port: 30005,
      failureThreshold: 30,
      periodSeconds: 10,
      timeoutSeconds: 5
    ],
    readinessProbe: [
      path: '/',
      port: 30005,
      initialDelaySeconds: 5,
      periodSeconds: 5,
      timeoutSeconds: 5
    ],
    livenessProbe: [
      path: '/',
      port: 30005,
      initialDelaySeconds: 30,
      periodSeconds: 10,
      timeoutSeconds: 5
    ]
  ],

  cronjobs: [
    [
      name: 'cleanup-task',
      schedule: '0 0 * * *',
      command: ['python', 'scripts/cleanup.py']
    ],
    // [
    //   name: 'sync-data',
    //   schedule: '*/15 * * * *',
    //   command: ['python', 'scripts/sync.py']
    // ]
  ],

  keda: [
    minReplicas: 2,
    maxReplicas: 6,
    pollingInterval: 30,
    cooldownPeriod: 300,

    advanced: [
      horizontalPodAutoscalerConfig: [
        behavior: [
          scaleUp: [
            stabilizationWindowSeconds: 0,
            policies: [
              [type: 'Pods', value: 2, periodSeconds: 60],
              [type: 'Percent', value: 25, periodSeconds: 60]
            ]
          ],
          scaleDown: [
            stabilizationWindowSeconds: 300,
            policies: [
              [type: 'Pods', value: 1, periodSeconds: 60]
            ]
          ]
        ]
      ]
    ],

    triggers: [
      [
        type: 'cpu',
        metricType: 'Utilization',
        metadata: [
          value: '75'
        ]
      ],
      [
        type: 'memory',
        metricType: 'Utilization',
        metadata: [
          value: '75'
        ]
      ],
      [
        type: 'prometheus',
        metadata: [
          serverAddress: prometheusHostUrl,
          query: "sum(rate(http_requests_total{app=\"${appName}\"}[2m]))",
          threshold: '50'
        ]
      ]
    ]
  ],

  hpa: [
    minReplicas: 2,
    maxReplicas: 6,
    cpuPercent: 75,
    memPercent: 75
  ],

  vpa: [
    mode: 'Auto'
  ],

  rollout: [
    enabled: true,
    autoPromotionEnabled: false,
    steps: [
      [setWeight: 25],
      [pause: [duration: '15s']],
      [analysis: "${appName}-analysis-prometheus"],
      [setWeight: 50],
      [analysis: ["${appName}-analysis-curl", "${appName}-analysis-prometheus"]],
      [pause: [:]],
      [setWeight: 100]
    ],

    smoke: [
      secretName: 'test-api-secret',
      paths: [
        'GET|/api/products',
        'GET|/admin/dashboard',
        'POST|/api/v1/search|{"keyword": "paracetamol", "limit": 10}|1',
        'POST|/api/auth/login|{"username": "healthcheck", "password": "dummy"}'
      ],
      timeout: '10',
      count: 3,
      interval: '5s',
      failureLimit: 1
    ],

    promHealth: [
        window: '5m',
        interval: '30s',
        count: 4,
        failureLimit: 1
    ],

    promHealthPerWeight: [
        '25': [ window: '2m' ],
        '50': [ window: '5m' ]
    ],

    analysis: [
      successfulRunHistoryLimit: 1,
      unsuccessfulRunHistoryLimit: 1
    ]
  ],

  build: [
    sourceCodePath : '.',
    dockerfilePath : '.',
    nodeOptions: '--max-old-space-size=3072',
    buildMemory: '4g',
    nextMaxWorkers: '2',
  ],

  python: [
    version       : 'python:3.11-alpine',
    requirements  : 'requirements.txt',
    unitTestCmd   : 'pytest --cov=. --cov-report=xml:coverage.xml --junitxml=test-report.xml',
    lintCmd       : 'flake8 . --count --show-source --statistics --tee --output-file=flake8.log',
    depScanCmd    : 'pip-audit -r requirements.txt -f json > pip-audit.json'
  ],

  reports: [
    coverage : 'coverage.xml',
    test     : 'test-report.xml',
    lint     : 'flake8.log',
    eslint   : ''
  ],

  sonarUserTokenCredentialId : 'SONAR_USER_TOKEN',
  sonarTokenId               : 'SONAR_TOKEN_ENV',
  coverageReportPath         : 'coverage.xml',
  sourcesPath                : '.',
  testsPath                  : 'tests',

  credentials: [
    gitlab       : 'GITLAB_CREDENTIALS',
    gitlab_text  : 'GITLAB_PAT_CREDENTIALS',
    scm          : 'GITLAB_CREDENTIALS',
    argocd       : 'ARGOCD_CREDENTIALS'
  ],

  env: [
    IMAGE_REGISTRY    : env.IMAGE_REGISTRY,
    JENKINS_HOST_URL  : env.JENKINS_HOST_URL,
    SONAR_HOST_URL    : env.SONAR_HOST_URL,
    ARGOCD_HOST_URL   : env.ARGOCD_HOST_URL,
    PROMETHEUS_HOST_URL: prometheusHostUrl,
    DEFECTDOJO_URL      : env.DEFECTDOJO_URL,
  ]
]

generalPipeline(cfg)
