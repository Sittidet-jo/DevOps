package org.devops.kustomize

class IngressHelper implements Serializable {

    def steps
    IngressHelper(steps = null) { this.steps = steps }

    /**
     * Build ingress YAML for the given config.
     * Returns empty string when ingress.enabled is false or absent.
     *
     * Supported controllers:
     *   'traefik'  → Traefik IngressRoute (traefik.io/v1alpha1 CRD)
     *   'haproxy'  → Standard Kubernetes Ingress + HAProxy annotations
     *   anything else → Standard Kubernetes Ingress with that value as ingress class
     *
     * Config shape (all fields optional except enabled + hosts/host):
     *
     *   ingress: [
     *     enabled    : true,
     *     controller : 'traefik',               // default: 'traefik'
     *     hosts      : [dev: 'a.local', prd: 'a.com'],  // per-env hostname map
     *     host       : 'fallback.example.com',  // used when hosts map has no match
     *     tls: [
     *       enabled     : false,                // default: false (HTTP only)
     *       secretName  : 'myapp-tls',          // HAProxy TLS secret / Traefik manual cert
     *       certResolver: 'letsencrypt',         // Traefik ACME resolver (optional)
     *       options     : 'default@kubernetescrd', // Traefik TLSOption — string or [name:,namespace:]
     *     ],
     *
     *     // ── Path rules ──────────────────────────────────────────────────────
     *     // Simple: all paths share the top-level pathType
     *     pathType   : 'Prefix',                // default: 'Prefix' (Prefix|Exact|ImplementationSpecific)
     *     path       : '/',                      // single path shorthand
     *     paths      : ['/', '/api'],            // multiple paths — all use top-level pathType
     *     // Advanced: per-path pathType (overrides top-level pathType per entry)
     *     paths      : [
     *       [path: '/',         pathType: 'Prefix'],
     *       [path: '/api/user', pathType: 'Exact'],
     *       [path: '/static',   pathType: 'Prefix', priority: 10],  // Traefik priority only
     *     ],
     *
     *     // ── Traefik-specific ─────────────────────────────────────────────────
     *     entryPoints : ['websecure'],           // default: ['web','websecure'] or ['websecure'] if TLS
     *     middlewares : ['default-headers@kubernetescrd'],  // string or [name:,namespace:]
     *
     *     // ── HAProxy / generic: extra annotations ────────────────────────────
     *     annotations : ['haproxy.org/timeout-connect': '5s', 'haproxy.org/load-balance': 'roundrobin'],
     *   ]
     */
    String buildIngress(Map config, boolean rolloutEnabled) {
        Map ing = (config.ingress ?: [:]) as Map
        if (!ing || !ing.enabled) return ''

        String controller = (ing.controller ?: 'traefik').toString().toLowerCase()
        switch (controller) {
            case 'traefik': return buildTraefikIngressRoute(config, ing, rolloutEnabled)
            case 'haproxy': return buildHaproxyIngress(config, ing, rolloutEnabled)
            default:        return buildGenericIngress(config, ing, rolloutEnabled, controller)
        }
    }

    // ── Traefik IngressRoute (CRD) ─────────────────────────────────────────────

    private String buildTraefikIngressRoute(Map config, Map ing, boolean rolloutEnabled) {
        String host    = resolveHost(config, ing)
        String svcName = resolveSvcName(config, rolloutEnabled)
        int    port    = (config.containerPort ?: 3000) as int
        String name    = "${config.projectName}-ingress"
        String ns      = (config.namespace ?: 'default').toString()

        Map tls = (ing.tls instanceof Map) ? ing.tls : [enabled: false]

        List<String> entryPoints = (ing.entryPoints instanceof List)
            ? ing.entryPoints.collect { it.toString() }
            : (tls.enabled ? ['websecure'] : ['web', 'websecure'])

        List<Map> pathRules = normalizePaths(ing)

        // Each path rule → its own route entry (idiomatic Traefik)
        String routesBlock = pathRules.collect { pr ->
            String matchExpr = traefikMatchExpr(host, pr.path, pr.pathType)
            String priorityLine = pr.priority != null ? "      priority: ${pr.priority}\n" : ''
            String mwBlock = buildTraefikMiddlewaresBlock(ing)
            """\
    - match: ${matchExpr}
      kind: Rule
${priorityLine}      services:
        - name: ${svcName}
          port: ${port}
${mwBlock}"""
        }.join('')

        String epLines   = entryPoints.collect { "    - ${it}" }.join('\n')
        String tlsBlock  = buildTraefikTlsBlock(tls)

        return """\
apiVersion: traefik.io/v1alpha1
kind: IngressRoute
metadata:
  name: ${name}
  namespace: ${ns}
spec:
  entryPoints:
${epLines}
  routes:
${routesBlock}${tlsBlock}"""
    }

    // ── Match expression helpers for Traefik ──────────────────────────────────

    private String traefikMatchExpr(String host, String path, String pathType) {
        if (path == '/') return "Host(`${host}`)"
        switch (pathType.toLowerCase()) {
            case 'exact': return "Host(`${host}`) && Path(`${path}`)"
            default:      return "Host(`${host}`) && PathPrefix(`${path}`)"
        }
    }

    private String buildTraefikMiddlewaresBlock(Map ing) {
        if (!(ing.middlewares instanceof List) || ing.middlewares.isEmpty()) return ''
        String out = "      middlewares:\n"
        ing.middlewares.each { mw ->
            if (mw instanceof Map) {
                out += "        - name: ${mw.name}\n"
                if (mw.namespace) out += "          namespace: ${mw.namespace}\n"
            } else {
                out += "        - name: ${mw}\n"
            }
        }
        return out
    }

    private String buildTraefikTlsBlock(Map tls) {
        if (!tls?.enabled) return ''
        String out = "  tls:\n"
        if (tls.certResolver) out += "    certResolver: ${tls.certResolver}\n"
        if (tls.secretName)   out += "    secretName: ${tls.secretName}\n"
        if (tls.options) {
            String optName = (tls.options instanceof Map) ? tls.options.name.toString() : tls.options.toString()
            String optNs   = (tls.options instanceof Map) ? tls.options.namespace?.toString() : null
            out += "    options:\n      name: ${optName}\n"
            if (optNs) out += "      namespace: ${optNs}\n"
        }
        return out
    }

    // ── HAProxy Ingress (standard Kubernetes Ingress + HAProxy annotations) ──

    private String buildHaproxyIngress(Map config, Map ing, boolean rolloutEnabled) {
        Map tls = (ing.tls instanceof Map) ? ing.tls : [enabled: false]

        Map builtAnnotations = ['kubernetes.io/ingress.class': 'haproxy']
        if (tls.enabled) builtAnnotations['haproxy.org/ssl-redirect'] = 'true'
        if (ing.annotations instanceof Map) builtAnnotations.putAll(ing.annotations)

        return buildStandardIngress(config, ing, rolloutEnabled, builtAnnotations, 'haproxy')
    }

    // ── Generic / other controllers (nginx, etc.) ─────────────────────────────

    private String buildGenericIngress(Map config, Map ing, boolean rolloutEnabled, String controller) {
        Map builtAnnotations = ['kubernetes.io/ingress.class': controller]
        if (ing.annotations instanceof Map) builtAnnotations.putAll(ing.annotations)

        return buildStandardIngress(config, ing, rolloutEnabled, builtAnnotations, controller)
    }

    // ── Shared builder for standard Kubernetes Ingress ────────────────────────

    private String buildStandardIngress(Map config, Map ing, boolean rolloutEnabled, Map annotations, String ingressClassName) {
        String host    = resolveHost(config, ing)
        String svcName = resolveSvcName(config, rolloutEnabled)
        int    port    = (config.containerPort ?: 3000) as int
        String name    = "${config.projectName}-ingress"
        String ns      = (config.namespace ?: 'default').toString()

        List<Map> pathRules = normalizePaths(ing)

        String annotationsBlock = annotations.collect { k, v -> "    ${k}: \"${v}\"" }.join('\n')

        String pathsBlock = pathRules.collect { pr ->
            """\
          - path: ${pr.path}
            pathType: ${pr.pathType}
            backend:
              service:
                name: ${svcName}
                port:
                  number: ${port}"""
        }.join('\n')

        Map tls = (ing.tls instanceof Map) ? ing.tls : [enabled: false]
        String tlsBlock = ''
        if (tls.enabled && tls.secretName) {
            tlsBlock = """\
  tls:
    - hosts:
        - ${host}
      secretName: ${tls.secretName}
"""
        }

        return """\
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: ${name}
  namespace: ${ns}
  annotations:
${annotationsBlock}
spec:
  ingressClassName: ${ingressClassName}
  rules:
    - host: ${host}
      http:
        paths:
${pathsBlock}
${tlsBlock}"""
    }

    // ── Shared helpers ────────────────────────────────────────────────────────

    /**
     * Normalize the paths field into List<Map[path, pathType, priority]>.
     * Accepts:
     *   paths: ['/', '/api']                              → all use top-level pathType
     *   paths: [[path: '/', pathType: 'Prefix'],
     *            [path: '/admin', pathType: 'Exact']]     → per-path override
     *   path: '/'                                         → single path shorthand
     */
    private List<Map> normalizePaths(Map ing) {
        String defaultType = (ing.pathType ?: 'Prefix').toString()
        List raw = (ing.paths instanceof List) ? ing.paths : [(ing.path ?: '/')]
        return raw.collect { entry ->
            if (entry instanceof Map) {
                return [
                    path    : (entry.path ?: '/').toString(),
                    pathType: (entry.pathType ?: defaultType).toString(),
                    priority: entry.priority,
                ]
            }
            return [path: entry.toString(), pathType: defaultType, priority: null]
        }
    }

    String resolveHost(Map config, Map ing) {
        def hosts = ing.hosts
        if (hosts instanceof Map) {
            def envHost = hosts[config.deployEnv?.toString()]
            if (envHost) return envHost.toString()
        }
        return (ing.host ?: "${config.projectName}.example.com").toString()
    }

    private String resolveSvcName(Map config, boolean rolloutEnabled) {
        String suffix = "-${config.deployEnv}"
        if (rolloutEnabled) {
            return "${config.serviceName}-stable${suffix}"
        }
        return "${config.serviceName}${suffix}"
    }
}
