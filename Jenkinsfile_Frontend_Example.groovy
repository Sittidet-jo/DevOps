/*frontend-sample-app*/
/* groovylint-disable-next-line UnusedVariable */
@Library('jenkins-shared-library@refactor') _

def projectZoneName = 'Project-Zone-Name'
def appName = 'frontend-sample-app'
def prometheusHostUrl = env.PROMETHEUS_HOST_URL

def cfg = [
  projectZoneName : projectZoneName,
  projectName : appName,
  language    : 'javascript',
  projectType : 'frontend',
  imageEnv    : 'dev',

  ci: [
    pipelineMode: 'build-deploy-app',
    forceRebuild: 'No',
    deployRegistry: 'gitlab',
    autoSync: 'Yes',
    deployStrategy: 'canary',
    kubeHealthCheck: 'No',
    analysis: 'No',
    autoScaling: 'vpa',
    dastScan: 'No',
    deployCronJobs: 'No',
    enableLogPvc: 'No'
  ],

  gitlab: [
    baseUrl      : 'https://skywalker.inet.co.th',
    registryHost : 'skywalker.inet.co.th:5050',
    sourcePath   : 'apps/frontend-sample-app',
    manifestPath : 'apps/frontend-sample-app',
    sourceBranch : 'main'
  ],

  deployment: [
    replicas        : 3,
    namespace       : 'default',
    containerPort   : 3000,
    targetPort      : 3000,
    nodePort        : 30001,
    imagePullSecret : 'registry-secret',
    envType         : 'none',
    cpuRequest      : '250m',
    cpuLimit        : '1000m',
    memRequest      : '512Mi',
    memLimit        : '1.5Gi',
    env: [
      HOSTNAME: '0.0.0.0',
      PORT: '3000'
    ],
    startupProbe: [
      path: '/',
      port: 3000,
      failureThreshold: 30,
      periodSeconds: 10,
      timeoutSeconds: 5
    ],
    readinessProbe: [
      path: '/',
      port: 3000,
      initialDelaySeconds: 5,
      periodSeconds: 5,
      timeoutSeconds: 5
    ],
    livenessProbe: [
      path: '/',
      port: 3000,
      initialDelaySeconds: 30,
      periodSeconds: 10,
      timeoutSeconds: 5
    ]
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
          [ path: '/',    pathType: 'Prefix' ]
      ],
  ],

  keda: [
    enabled: true,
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
      //     serverAddress : prometheusHostUrl,
      //     query         : "sum(rate(http_requests_total{app=\"${appName}\",job=\"${appName}\"}[2m]))",
      //     threshold     : '50'
      //   ]
      // ]
    ]
  ],

  hpa: [
    minReplicas: 2,
    maxReplicas: 10,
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
      [setWeight: 25],
      [pause: [duration: '15s']],
      [analysis: "${appName}-app-analysis-prometheus"],
      [setWeight: 50],
      [analysis: ["${appName}-analysis-curl", "${appName}-app-analysis-prometheus"]],
      [pause: [:]],
      [setWeight: 100]
    ],

    smoke: [
      paths: [
        'GET|/',
      ],
      timeout: "10",
      count: 3,
      smoke_interval: "5s",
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
    sourceCodePath  : '.',
    dockerfilePath  : '.',
    nodeOptions     : '--max-old-space-size=3072',
    buildMemory     : '8g',
    nextMaxWorkers  : '2'
  ],

  node: [
    version: 'node:20-alpine'
  ],

  reports: [
    eslint   : 'eslint-report.json',
    coverage : 'coverage/lcov.info',
    test     : 'test-report.xml'
  ],

  sonarUserTokenCredentialId : 'SONAR_USER_TOKEN',
  sonarTokenId               : 'SONAR_TOKEN_ENV',
  coverageReportPath         : 'coverage/lcov.info',
  sourcesPath                : 'src',
  testsPath                  : 'tests',

  credentials: [
    gitlab       : 'GITLAB_CREDENTIALS',
    gitlab_text  : 'GITLAB_PAT_CREDENTIALS',
    scm          : 'GITLAB_CREDENTIALS',
    argocd       : 'ARGOCD_CREDENTIALS',
    frontend_env : [
      prd: 'FRONTEND_ENV',
    ],
  ],

  env: [
    IMAGE_REGISTRY      : env.IMAGE_REGISTRY,
    JENKINS_HOST_URL    : env.JENKINS_HOST_URL,
    SONAR_HOST_URL      : env.SONAR_HOST_URL,
    ARGOCD_HOST_URL     : env.ARGOCD_HOST_URL,
    PROMETHEUS_HOST_URL : prometheusHostUrl,
    DEFECTDOJO_URL      : env.DEFECTDOJO_URL,
  ]
]

generalPipeline(cfg)
