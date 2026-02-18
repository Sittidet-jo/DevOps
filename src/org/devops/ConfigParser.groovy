package org.devops

class ConfigParser implements Serializable {

    static def toSerializable(obj) {
        if (obj instanceof Map) {
            return obj.collectEntries { k, v -> [(k): toSerializable(v)] } as HashMap
        } else if (obj instanceof List) {
            return obj.collect { toSerializable(it) } as ArrayList
        } else {
            return obj
        }
    }

    private static String normalizeYesNo(val) {
        def v = val?.toString()?.trim()
        if (!v || v == 'Default') return null

        if (v.equalsIgnoreCase('yes')) return 'Yes'
        if (v.equalsIgnoreCase('no'))  return 'No'
        return null
    }

    static Map resolveRuntimeConfig(Map baseCfg, Map params) {
        def getParam = { String name -> 
        def val = (params?.get(name) ?: '').toString().trim()
        return (val == 'Default') ? '' : val
    }

        def paramEnv = getParam('deployENV')
        baseCfg.deployEnv = paramEnv ? paramEnv.toLowerCase()
                                        : (baseCfg.imageEnv?.toString() ?: 'dev').toLowerCase()
        baseCfg.enableAutoSync = ['test', 'dev', 'uat', 'poc'].contains(baseCfg.deployEnv)

        baseCfg.runQC = normalizeYesNo(getParam('runQualityChecks'))
                        ?: normalizeYesNo(baseCfg?.ci?.runQualityChecks ?: baseCfg?.runQualityChecks)
                        ?: 'No'

        baseCfg.forceRebuild = normalizeYesNo(getParam('forceRebuild'))
                                ?: normalizeYesNo(baseCfg?.ci?.forceRebuild ?: baseCfg?.forceRebuild)
                                ?: 'No'

        baseCfg.createApp = normalizeYesNo(getParam('createApp'))
                            ?: normalizeYesNo(baseCfg?.ci?.createApp ?: baseCfg?.createApp)
                            ?: 'Yes'

        baseCfg.autoSync = normalizeYesNo(getParam('autoSync'))
                            ?: normalizeYesNo(baseCfg?.ci?.autoSync ?: baseCfg?.autoSync)
                            ?: 'No'

        baseCfg.kubeHealthCheck = normalizeYesNo(getParam('kubeHealthCheck'))
                                    ?: normalizeYesNo(baseCfg?.ci?.kubeHealthCheck ?: baseCfg?.kubeHealthCheck)
                                    ?: 'No'

        baseCfg.analysis = normalizeYesNo(getParam('analysis'))
                            ?: normalizeYesNo(baseCfg?.ci?.analysis ?: baseCfg?.analysis)
                            ?: 'No'
                        
        baseCfg.dastScan = normalizeYesNo(getParam('dastScan'))
                            ?: normalizeYesNo(baseCfg?.ci?.dastScan ?: baseCfg?.dastScan)
                            ?: 'No'

        def paramDR = getParam('deployRegistry')
        def configDR = (baseCfg?.ci?.deployRegistry ?: baseCfg?.deployRegistry)?.toString()
        baseCfg.deployRegistry = paramDR ?: (configDR ?: 'gitlab')

        def paramDS = getParam('deployStrategy')
        def configDS = (baseCfg?.ci?.deployStrategy ?: baseCfg?.deployStrategy)?.toString()
        baseCfg.deployStrategy = paramDS ?: (configDS ?: 'deployment')

        def paramAt = getParam('autoScaling')
        def configAt = (baseCfg?.ci?.autoScaling ?: baseCfg?.autoScaling)?.toString()

        def defaultStrategy = ['prd', 'prod'].contains(baseCfg.deployEnv) ? 'hpa' : 'vpa'

        baseCfg.scalingStrategy = (paramAt ?: (configAt ?: defaultStrategy)).toLowerCase()

        baseCfg.enableAutoSync = ['hpa', 'vpa', 'keda'].contains(baseCfg.scalingStrategy)

        return baseCfg
    }

    static Map rolloutSpecFromConfig(Map cfg) {
        def ro = (cfg?.rollout ?: [:])

        boolean enabled = ro.enabled in [true, 'true', 'True', 'YES', 'Yes']
        if (!enabled) return [:]

        boolean auto = ro.autoPromotionEnabled in [true, 'true', 'True', 'YES', 'Yes']

        List<Map> defaultSteps = [[setWeight: 50], [pause: [:]], [setWeight: 100]]

        def normalize = { Object raw ->
            if (!(raw instanceof List)) return defaultSteps
            List<Map> out = []
            raw.each { s ->
                if (!(s instanceof Map)) return

                if (s.containsKey('setWeight')) {
                    Integer w = null
                    try { w = (s.setWeight as Integer) } catch (ignore) { w = null }
                    if (w != null && w >= 0 && w <= 100) out << [setWeight: w]
                }
                else if (s.containsKey('pause')) {
                    def pv = s.pause
                    if (pv instanceof Map) {
                        def dur = pv.duration?.toString()?.trim()
                        out << (dur ? [pause: [duration: dur]] : [pause: [:]])
                    } else {
                        out << [pause: [:]]
                    }
                }
                else if (s.containsKey('analysis')) {
                    out << [analysis: s.analysis]
                }
            }
            return out ? out : defaultSteps
        }

        return [
            strategy: [
                canary: [
                    autoPromotionEnabled: auto,
                    steps: normalize(ro.steps)
                ]
            ]
        ]
    }

    // Map ensureApiSpecConfig(Map cfg) {
    //     if (cfg.projectType != 'backend') {
    //         return cfg
    //     }

    //     if (!cfg.apiSpec) {
    //         switch (cfg.language) {
    //   case 'python':
    //                 cfg.apiSpec = [
    //       enabled: true,
    //       type   : 'http',
    //       path   : '/swagger.json',
    //       format : 'openapi'
    //     ]
    //                 break
    //   case 'nodejs':
    //                 cfg.apiSpec = [
    //       enabled: true,
    //       type   : 'http',
    //       path   : '/swagger.json',
    //       format : 'openapi'
    //     ]
    //                 break
    //   case 'go':
    //                 cfg.apiSpec = [
    //       enabled    : true,
    //       type       : 'command',
    //       generateCmd: 'swag init -g main.go -o docs',
    //       outputFile : 'docs/swagger.json',
    //       format     : 'openapi'
    //     ]
    //                 break
    //   default:
    //     cfg.apiSpec = [ enabled: false ]
    //         }
    //     }

    //     return cfg
    // }

}
