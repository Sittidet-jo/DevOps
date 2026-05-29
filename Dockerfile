FROM jenkins/jenkins:lts-jdk21

# Plugins are managed via Jenkins-ArgoCD/base/plugins.yaml (ConfigMap + init container).
# This image only adds OS tools needed by the controller itself.

USER root

ENV CASC_JENKINS_CONFIG=/var/jenkins_home/jcasc

RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates curl gnupg2 \
    git jq \
    && rm -rf /var/lib/apt/lists/*

RUN curl -sLO "https://dl.k8s.io/release/$(curl -sL https://dl.k8s.io/release/stable.txt)/bin/linux/amd64/kubectl" \
    && chmod +x kubectl && mv kubectl /usr/local/bin/ \
    && echo "kubectl installed: $(kubectl version --client --short 2>/dev/null || kubectl version --client)"

USER jenkins
