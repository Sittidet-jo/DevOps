/*test-ea-dashboard*/
/* groovylint-disable-next-line UnusedVariable */
@Library('jenkins-shared-library@k8s') _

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
    pipelineMode: 'build-deploy-app',
    forceRebuild: 'No',
    deployRegistry: 'gitlab',
    autoSync: 'No',
    deployStrategy: 'canary',
    kubeHealthCheck: 'Yes',
    analysis: 'Yes',
    autoScaling: 'hpa',
    dastScan: 'Yes',
    enableLogPvc: 'Yes'
  ],

  gitlab: [
    baseUrl      : 'https://skywalker.inet.co.th',
    registryHost : 'skywalker.inet.co.th:5050',
    sourcePath   : 'onewatch-ea/test-ea-dashboard',
    manifestPath : 'onewatch-ea/test-ea-dashboard',
    sourceBranch : 'main'
  ],

  deployment: [
    replicas        : 3,
    namespace       : 'default',
    containerPort   : 10104,
    targetPort      : 10104,
    nodePort        : 30020,
    imagePullSecret : 'registry-secret',
    envType       : 'config.yaml', // env, configMap
    secretName    : 'app-config-secret',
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
            [ mountPath: '/app/logs',    subPath: 'logs'    ],
            // [ mountPath: '/app/uploads', subPath: 'uploads' ],
        ],
    ],

    cpuRequest      : '350m',
    cpuLimit        : '750m',
    memRequest      : '256Mi',
    memLimit        : '512Mi',
    // progressDeadlineSeconds: 120,
    startupProbe: [
      path: '/health/startup',
      port: 10104,
      failureThreshold: 20,
      periodSeconds: 6,
      timeoutSeconds: 5
    ],
    readinessProbe: [
      path: '/health/ready',
      port: 10104,
      initialDelaySeconds: 5,
      periodSeconds: 10,
      timeoutSeconds: 5
    ],
    livenessProbe: [
      path: '/health/live',
      port: 10104,
      initialDelaySeconds: 30,
      periodSeconds: 20,
      timeoutSeconds: 5
    ]
  ],

  cronjobs: [
    [
      name: 'get-vm-data',
      schedule: '10 * * * *',
      command: ['python', 'script_test.py'],
      env: [
        BASE_URL: "http://${appName}-service-stable-dev:10104"
      ]
    ],
    // [
    //   name: 'sync-data',
    //   schedule: '*/15 * * * *',
    //   command: ['python', 'scripts/sync.py']
    // ]
  ],

  ingress: [
      enabled    : true,
      controller : 'haproxy',
      hosts: [
          dev: 'app.demo.sdi.inet.co.th',
          uat: 'app.demo.sdi.inet.co.th',
          prd: 'moodle.demo.sdi.inet.co.th',
      ],
      tls: [
          enabled     : false,
          // certResolver: 'letsencrypt',
      ],
      entryPoints: ['web'],
      paths: [
          [ path: '/api/',    pathType: 'Prefix' ]
      ],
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
      // [
      //   type: 'prometheus',
      //   metadata: [
      //     serverAddress: prometheusHostUrl,
      //     query: "sum(rate(http_requests_total{app=\"${appName}\"}[2m]))",
      //     threshold: '50'
      //   ]
      // ]
    ]
  ],

  hpa: [
    minReplicas: 2,
    maxReplicas: 6,
    cpuPercent: 75,
    memPercent: 75,
    behavior: [
      scaleUp: [
        stabilizationWindowSeconds: 0,
        policies: [
          [type: 'Pods',    value: 2,  periodSeconds: 60],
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
  ],

  pdb: [
    enabled: true,
    minAvailable: 1
  ],

  vpa: [
    mode: 'Off'
  ],

  rollout: [
    enabled: true,
    autoPromotionEnabled: false,
    steps: [
      [setWeight: 0],
      [pause: [:]],
      [setWeight: 25],
      [pause: [duration: '15s']],
      [analysis: ["${appName}-analysis-newman"]], 
      [setWeight: 50],
      [analysis: ["${appName}-analysis-newman", "${appName}-analysis-prometheus"]], 
      [pause: [duration: '15s']],
      [setWeight: 100]
    ],

    smoke: [
      secretName: "test-api-secret",
      testFilePath: "tests/smoke-test.json",
      timeout: "10",
      count: 3,
      interval: "5s",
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
    IMAGE_REGISTRY      : env.IMAGE_REGISTRY,
    JENKINS_HOST_URL    : env.JENKINS_HOST_URL,
    SONAR_HOST_URL      : env.SONAR_HOST_URL,
    ARGOCD_HOST_URL     : env.ARGOCD_HOST_URL,
    PROMETHEUS_HOST_URL : prometheusHostUrl,
  ]
]

generalPipeline(cfg)
