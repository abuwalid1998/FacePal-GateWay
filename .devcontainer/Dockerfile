# Tools container with pinned versions (stage B). Every engineer, agent and the `make` targets
# use the same versions. Update through Renovate pull requests.
FROM mcr.microsoft.com/devcontainers/base:ubuntu-24.04

ARG JDK_VERSION=21
ARG GO_VERSION=1.24.7
ARG NODE_MAJOR=22
ARG TERRAFORM_VERSION=1.9.8
ARG TERRAGRUNT_VERSION=0.69.1
ARG KUBECTL_VERSION=1.31.2
ARG HELM_VERSION=3.16.2
ARG KYVERNO_VERSION=1.13.4
ARG COSIGN_VERSION=2.4.1
ARG SYFT_VERSION=1.16.0
ARG TRIVY_VERSION=0.57.0
ARG ARGOCD_VERSION=2.13.1
ARG VAULT_VERSION=1.18.1
ARG OASDIFF_VERSION=1.10.25

RUN apt-get update && apt-get install -y --no-install-recommends \
      openjdk-${JDK_VERSION}-jdk-headless softhsm2 opensc jq make unzip python3-pip pre-commit \
    && rm -rf /var/lib/apt/lists/*

RUN curl -fsSL https://go.dev/dl/go${GO_VERSION}.linux-amd64.tar.gz | tar -C /usr/local -xz
ENV PATH=/usr/local/go/bin:/root/go/bin:/home/vscode/go/bin:$PATH

RUN curl -fsSL https://deb.nodesource.com/setup_${NODE_MAJOR}.x | bash - && apt-get install -y nodejs

RUN set -eux; cd /tmp; \
    curl -fsSLO https://releases.hashicorp.com/terraform/${TERRAFORM_VERSION}/terraform_${TERRAFORM_VERSION}_linux_amd64.zip; \
    unzip terraform_${TERRAFORM_VERSION}_linux_amd64.zip -d /usr/local/bin; \
    curl -fsSL -o /usr/local/bin/terragrunt https://github.com/gruntwork-io/terragrunt/releases/download/v${TERRAGRUNT_VERSION}/terragrunt_linux_amd64; \
    curl -fsSL -o /usr/local/bin/kubectl https://dl.k8s.io/release/v${KUBECTL_VERSION}/bin/linux/amd64/kubectl; \
    curl -fsSL https://get.helm.sh/helm-v${HELM_VERSION}-linux-amd64.tar.gz | tar -xz --strip-components=1 -C /usr/local/bin linux-amd64/helm; \
    curl -fsSL https://github.com/kyverno/kyverno/releases/download/v${KYVERNO_VERSION}/kyverno-cli_v${KYVERNO_VERSION}_linux_x86_64.tar.gz | tar -xz -C /usr/local/bin kyverno; \
    curl -fsSL -o /usr/local/bin/cosign https://github.com/sigstore/cosign/releases/download/v${COSIGN_VERSION}/cosign-linux-amd64; \
    curl -fsSL https://raw.githubusercontent.com/anchore/syft/main/install.sh | sh -s -- -b /usr/local/bin v${SYFT_VERSION}; \
    curl -fsSL https://github.com/aquasecurity/trivy/releases/download/v${TRIVY_VERSION}/trivy_${TRIVY_VERSION}_Linux-64bit.tar.gz | tar -xz -C /usr/local/bin trivy; \
    curl -fsSL -o /usr/local/bin/argocd https://github.com/argoproj/argo-cd/releases/download/v${ARGOCD_VERSION}/argocd-linux-amd64; \
    curl -fsSLO https://releases.hashicorp.com/vault/${VAULT_VERSION}/vault_${VAULT_VERSION}_linux_amd64.zip; \
    unzip vault_${VAULT_VERSION}_linux_amd64.zip -d /usr/local/bin; \
    chmod +x /usr/local/bin/*; rm -f /tmp/*.zip

RUN GOBIN=/usr/local/bin go install github.com/oasdiff/oasdiff@v${OASDIFF_VERSION}
