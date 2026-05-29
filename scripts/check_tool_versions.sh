#!/bin/bash
# check_tool_versions.sh
# Compares installed tool versions against latest GitHub releases.
# Outputs JSON: {"security":[...], "devops":[...]}
# Exit 0 = all up to date, Exit 1 = outdated tools found

GITHUB_API="https://api.github.com/repos"

# ── Helpers ────────────────────────────────────────────────────────────────────

gh_latest() {
    curl -sS --retry 3 --retry-delay 5 \
        "${GITHUB_API}/$1/releases/latest" \
        | jq -r '.tag_name // "unknown"'
}

normalize() {
    # Strip leading v and kustomize/ prefix
    echo "$1" | sed 's/^v//; s/^kustomize\///'
}

tool_json() {
    local name="$1" installed="$2" latest_raw="$3"
    local installed_norm latest_norm outdated
    installed_norm=$(normalize "$installed")
    latest_norm=$(normalize "$latest_raw")
    if [ "$installed_norm" = "unknown" ] || [ "$latest_norm" = "unknown" ]; then
        outdated="false"
    elif [ "$installed_norm" != "$latest_norm" ]; then
        outdated="true"
    else
        outdated="false"
    fi
    printf '{"name":"%s","installed":"%s","latest":"%s","outdated":%s}' \
        "$name" "$installed_norm" "$latest_norm" "$outdated"
}

# ── Get installed versions ─────────────────────────────────────────────────────

TRIVY_VER=$(trivy --version 2>/dev/null \
    | grep '^Version:' | awk '{print $2}' || echo "unknown")

ARGOCD_VER=$(argocd version --client 2>/dev/null \
    | head -1 | grep -oP '[\d]+\.[\d]+\.[\d]+' | head -1 || echo "unknown")

KUSTOMIZE_VER=$(kustomize version 2>/dev/null \
    | grep -oP '[\d]+\.[\d]+\.[\d]+' | head -1 || echo "unknown")

YQ_VER=$(yq --version 2>/dev/null \
    | grep -oP '[\d]+\.[\d]+\.[\d]+' || echo "unknown")

SONAR_VER=$(sonar-scanner --version 2>/dev/null \
    | grep 'SonarScanner [0-9]' | grep -oP '[\d]+\.[\d]+\.[\d]+\.[0-9]+' | head -1 || echo "unknown")

# ── Get latest versions from GitHub ───────────────────────────────────────────

TRIVY_LATEST=$(gh_latest    "aquasecurity/trivy")
ARGOCD_LATEST=$(gh_latest   "argoproj/argo-cd")
KUSTOMIZE_LATEST=$(gh_latest "kubernetes-sigs/kustomize" \
    | sed 's/^kustomize\///')
YQ_LATEST=$(gh_latest       "mikefarah/yq")
SONAR_LATEST=$(gh_latest    "SonarSource/sonar-scanner-cli")

# ── Build JSON output ──────────────────────────────────────────────────────────

TRIVY_JSON=$(tool_json    "Trivy"         "$TRIVY_VER"     "$TRIVY_LATEST")
ARGOCD_JSON=$(tool_json   "ArgoCD"        "$ARGOCD_VER"    "$ARGOCD_LATEST")
KUSTOMIZE_JSON=$(tool_json "Kustomize"    "$KUSTOMIZE_VER" "$KUSTOMIZE_LATEST")
YQ_JSON=$(tool_json       "yq"            "$YQ_VER"        "$YQ_LATEST")
SONAR_JSON=$(tool_json    "SonarScanner"  "$SONAR_VER"     "$SONAR_LATEST")

RESULT="{\"security\":[${TRIVY_JSON}],\"devops\":[${ARGOCD_JSON},${KUSTOMIZE_JSON},${YQ_JSON},${SONAR_JSON}]}"
echo "$RESULT"

# ── Exit code: 1 if any outdated ──────────────────────────────────────────────
echo "$RESULT" | jq -e '[.security[], .devops[]] | any(.outdated)' > /dev/null
