#!/usr/bin/env bash
# make new-service NAME=x LANG=kotlin|go: a new service under services/<name>, complete from
# day one (logs with masking, traces, metrics, health, Vault DB credentials, outbox, Flyway,
# Helm values). The services ApplicationSet deploys it to every cell once it is merged.
set -euo pipefail
cd "$(dirname "$0")/.."
name=${1:-}; lang=${2:-}
[[ "$name" =~ ^[a-z][a-z0-9-]{1,30}[a-z0-9]$ ]] || { echo "NAME must be lower-case letters, digits and dashes, e.g. risk-engine" >&2; exit 1; }
[[ "$lang" == kotlin || "$lang" == go ]] || { echo "LANG must be kotlin or go" >&2; exit 1; }
dest="services/$name"
[ -e "$dest" ] && { echo "$dest already exists" >&2; exit 1; }
snake=${name//-/_}
pkg=${name//-/}

copy() { # copy a template without build output
  mkdir -p "$dest"
  tar -C "templates/$1" --exclude=./build --exclude=./.gradle -cf - . | tar -C "$dest" -xf -
}

if [ "$lang" = go ]; then
  copy go-service
  grep -rl 'go-service' "$dest" | xargs sed -i "s/go-service/$name/g"
  sed -i "s/^const serviceName = .*/const serviceName = \"$name\"/" "$dest/main.go"
  sed -i "s|templates/go-service|services/$name|g" "$dest/Dockerfile"
else
  copy kotlin-service
  src="$dest/src/main/kotlin/example/facepal"
  test_src="$dest/src/test/kotlin/example/facepal"
  mv "$src/template" "$src/$pkg"
  mv "$test_src/template" "$test_src/$pkg"
  grep -rl 'example.facepal.template\|kotlin-service\|kotlin_service' "$dest" | xargs sed -i \
    -e "s/example\.facepal\.template/example.facepal.$pkg/g" \
    -e "s/kotlin-service/$name/g" -e "s/kotlin_service/$snake/g"
  sed -i "s|templates/kotlin-service|services/$name|g" "$dest/Dockerfile" "$dest/CLAUDE.md" 2>/dev/null || true
  printf '\ninclude(":services:%s")\nproject(":services:%s").projectDir = file("services/%s")\n' "$name" "$name" "$name" >> settings.gradle.kts
  printf "SELECT 'CREATE DATABASE %s' WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = '%s')\\\\gexec\n" "$snake" "$snake" \
    >> platform/local/ysql/init.sql
fi
sed -i "s|/facepal/[a-z0-9-]*$|/facepal/$name|; s|facepal/go-service|facepal/$name|; s|facepal/kotlin-service|facepal/$name|" "$dest/deploy/values.yaml"

cat <<MSG
Created $dest ($lang).
Next:
  1. Write its stage card section and contract first (docs/stages, contracts/).
  2. Add "$name" to the registry list in infra/live/*/site-b/registry/terragrunt.hcl.
  3. Run the tests: $( [ "$lang" = go ] && echo "go test ./$dest/..." || echo "./gradlew :services:$name:test" )
  4. Merge: Argo CD deploys it to every cell; Vault roles come from its deploy/values.yaml.
MSG
