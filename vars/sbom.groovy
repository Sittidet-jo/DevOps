// vars/sbom.groovy
def call(Map cfg = [:]) {
  def image = (cfg.image ?: error('[sbom] image is required'))

  def spdxOut = (cfg.spdxOutput ?: 'sbom.spdx.json')
  def cdxOut  = (cfg.cdxOutput  ?: 'sbom.cyclonedx.json')
  def credentialsId = (cfg.credentialsId ?: 'GITLAB_DEPLOY_TOKEN')

  echo "[sbom] Generating SBOM for image: ${image}"
  echo "[sbom]  - SPDX        -> ${spdxOut}"
  echo "[sbom]  - CycloneDX   -> ${cdxOut}"

  def proxyEnv = []
  ['HTTP_PROXY', 'HTTPS_PROXY', 'NO_PROXY', 'http_proxy', 'https_proxy', 'no_proxy'].each { k ->
    if (env[k]) proxyEnv << "${k}='${env[k]}'"
  }

  def proxyExport = proxyEnv ? "export ${proxyEnv.join(' ')}" : "echo '[sbom] No proxy env configured'"

  try {
    withCredentials([usernamePassword(credentialsId: credentialsId,
                                     usernameVariable: 'TRIVY_USERNAME',
                                     passwordVariable: 'TRIVY_PASSWORD')]) {
      sh """#!/usr/bin/env bash
        set -euo pipefail

        ${proxyExport}
        export TRIVY_AUTH_URL=\$(echo "${image}" | cut -d'/' -f1)

        echo "[sbom] Generating SPDX SBOM with Trivy..."
        TRIVY_USERNAME=\$TRIVY_USERNAME TRIVY_PASSWORD=\$TRIVY_PASSWORD \\
        trivy image \\
          --format spdx-json \\
          --output ${spdxOut} \\
          --no-progress \\
          "${image}"

        echo "[sbom] Generating CycloneDX SBOM with Trivy..."
        TRIVY_USERNAME=\$TRIVY_USERNAME TRIVY_PASSWORD=\$TRIVY_PASSWORD \\
        trivy image \\
          --format cyclonedx \\
          --output ${cdxOut} \\
          --no-progress \\
          "${image}"

        echo "[sbom] Generated SBOM files:"
        ls -lh ${spdxOut} ${cdxOut} || true

        echo "[sbom] SPDX preview:"
        head -c 200 "${spdxOut}" || true
        echo
        echo "[sbom] CycloneDX preview:"
        head -c 200 "${cdxOut}" || true
        echo
      """
    }
  } catch (e) {
    echo "[sbom] Failed to generate SBOM for ${image}"
    error(e.toString())
  }

  archiveArtifacts artifacts: "${spdxOut},${cdxOut}"
}
