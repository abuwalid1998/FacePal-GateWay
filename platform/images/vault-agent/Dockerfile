# The Vault agent the injector adds to every pod with secrets (ADR-0092). The admission policies
# refuse the upstream image, so FacePal builds its own from the same release, pinned by digest, and
# build-sign.yml signs it. The injector starts it through /bin/sh, so it keeps upstream's base; the
# base's security updates come with each build. Build from the repository root:
#   docker build -f platform/images/vault-agent/Dockerfile .
FROM hashicorp/vault:1.18.1@sha256:3580fa352195aa7e76449cb8fadeef6d2f90a454c38982d30cf094e9013be786
RUN apk upgrade --no-cache
USER 100:1000
