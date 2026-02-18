// vars/notifier.groovy
def call(Map config) {
    def val = { k, fb = '-' ->
        def x = config[k]
        (x != null && x.toString().trim()) ? x : fb
    }

    def projectName       = val('projectName')
    def imageTag          = val('imageTag')
    def fullImageUrl      = val('fullImageUrl')
    def deployRegistry    = val('deployRegistry')
    def deployEnv         = (config.deployEnv ?: config.imageEnv ?: '-')
    def sourceRepo        = val('sourceRepo')
    def manifestRepo      = val('manifestRepo')
    def manifestBranch    = val('manifestBranch')
    def argocdApp         = val('argocdApp')
    def autoSync          = val('autoSync')
    def forceRebuild      = val('forceRebuild')

    def status            = (config.status ?: 'UNKNOWN').toString().trim()
    def errorMessage      = val('errorMessage')
    def buildUrl          = val('buildUrl')
    def jobName           = val('jobName')
    def duration          = val('duration')

    def internalRegistry  = val('internalRegistry')
    def gitlabRegistryHost = val('gitlabRegistryHost')
    def gitlabImagePath   = val('gitlabImagePath')

    def computedImage = '-'
    if (fullImageUrl != '-') {
        computedImage = fullImageUrl
    } else {
        if (deployRegistry == 'gitlab' && gitlabRegistryHost != '-' && gitlabImagePath != '-' && deployEnv != '-' && imageTag != '-') {
            computedImage = "${gitlabRegistryHost}/${gitlabImagePath}/${deployEnv}:${imageTag}"
        } else if (internalRegistry != '-' && projectName != '-' && deployEnv != '-' && imageTag != '-') {
            computedImage = "${internalRegistry}/${projectName}/${deployEnv}:${imageTag}"
        }
    }

    def titleMap = [
    SUCCESS  : 'DEPLOYMENT SUCCESS ✅',
    FAILURE  : 'DEPLOYMENT FAILED ❌',
    UNSTABLE : 'PIPELINE UNSTABLE ⚠️',
    ABORTED  : 'PIPELINE ABORTED 🛑',
    NOT_BUILT: 'PIPELINE SKIPPED ⏭️'
    ]
    def tailMap = [
    SUCCESS  : 'Pipeline completed successfully!',
    FAILURE  : 'Pipeline failed — please check logs.',
    UNSTABLE : 'Quality gate or tests are unstable.',
    ABORTED  : 'Pipeline was aborted.',
    NOT_BUILT: 'No build was performed.'
    ]
    def title = titleMap.get(status, 'PIPELINE STATUS ℹ️')
    def tail  = tailMap.get(status, "Pipeline finished with status: ${status}")

    echo """
${title}
---------------------------------------------
Project          : ${projectName}
Environment      : ${deployEnv}
Deploy Registry  : ${deployRegistry}
Version          : ${imageTag}
Image Used       : ${computedImage}
Force Rebuild    : ${forceRebuild == 'Yes' ? 'Yes (no-cache)' : 'No (cache)'}
Source Repo      : ${sourceRepo}
Manifest Repo    : ${manifestRepo}
Manifest Ref     : ${manifestBranch}
ArgoCD App       : ${argocdApp}
Auto Sync        : ${autoSync}
---------------------------------------------
Job              : ${jobName}
Build URL        : ${buildUrl}
Duration         : ${duration}
Status           : ${status}
${errorMessage != '-' ? "Error            : ${errorMessage}\n" : ''}
${tail}
"""
}
