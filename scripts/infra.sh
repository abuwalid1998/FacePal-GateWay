#!/usr/bin/env bash
# Infrastructure checks that run without a cloud account: Terraform fmt, validate and module
# tests (mocked providers, nothing is created), Helm lint and render of the base chart.
set -euo pipefail
cd "$(dirname "$0")/.."
terraform fmt -check -recursive infra/
for d in infra/modules/*/; do
  echo "== $d"
  (cd "$d" && terraform init -backend=false -input=false >/dev/null && terraform validate && terraform test)
done
helm lint platform/charts/facepal-service -f platform/charts/facepal-service/ci/test-values.yaml
helm template ci platform/charts/facepal-service -f platform/charts/facepal-service/ci/test-values.yaml > /dev/null
for v in services/*/deploy/values.yaml services/*/deploy-*/values.yaml sim/*/deploy/values.yaml; do
  [ -e "$v" ] || continue
  helm template ci platform/charts/facepal-service -f "$v" --set cell=cell-01 > /dev/null && echo "renders: $v"
done
