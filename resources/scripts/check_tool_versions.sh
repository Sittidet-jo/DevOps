#!/bin/bash
# check_tool_versions.sh
# Checks installed tool versions against latest GitHub releases.
# Outputs a single JSON line on stdout:
#   {"security":[{"name":"trivy","installed":"X","latest":"Y","outdated":true/false}],
#    "devops":[...]}

set -euo pipefail

github_latest() {
    local repo=$1
    curl -sS --retry 3 --retry-delay 5 \
        -H "Accept: application/vnd.github+json" \
        "https://api.github.com/repos/${repo}/releases/latest" \
        | grep '"tag_name"' | head -1 | cut -d'"' -f4 | sed 's/^v//'
}

installed_version() {
    local cmd=$1
    case "$cmd" in
        trivy)      trivy --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -1 ;;
        argocd)     argocd version --client --short 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -1 ;;
        kustomize)  kustomize version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -1 ;;
        yq)         yq --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -1 ;;
        *)          echo "unknown" ;;
    esac
}

tool_entry() {
    local name=$1
    local installed=$2
    local latest=$3
    local outdated="false"
    [ "$installed" != "$latest" ] && outdated="true"
    printf '{"name":"%s","installed":"%s","latest":"%s","outdated":%s}' \
        "$name" "$installed" "$latest" "$outdated"
}

# Security tools
trivy_installed=$(installed_version trivy)
trivy_latest=$(github_latest "aquasecurity/trivy")

# DevOps tools
argocd_installed=$(installed_version argocd)
argocd_latest=$(github_latest "argoproj/argo-cd")

kustomize_installed=$(installed_version kustomize)
kustomize_latest=$(github_latest "kubernetes-sigs/kustomize" | sed 's/kustomize\///')

yq_installed=$(installed_version yq)
yq_latest=$(github_latest "mikefarah/yq")

security=$(tool_entry "trivy" "$trivy_installed" "$trivy_latest")
devops=$(tool_entry "argocd" "$argocd_installed" "$argocd_latest")
devops="${devops},$(tool_entry "kustomize" "$kustomize_installed" "$kustomize_latest")"
devops="${devops},$(tool_entry "yq" "$yq_installed" "$yq_latest")"

echo "{\"security\":[${security}],\"devops\":[${devops}]}"
