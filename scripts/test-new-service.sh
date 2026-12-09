#!/usr/bin/env bash
# Proves `make new-service` produces services that build and pass their tests, in a scratch
# copy of the repository so the working tree is untouched.
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
# Tracked and new files as they are now: files deleted in the working tree are left out.
git ls-files -co --exclude-standard -z | while IFS= read -r -d '' f; do [[ -e "$f" ]] && printf '%s\0' "$f"; done |
  tar --null -T - -cf - | tar -C "$work" -xf -
cd "$work"
./scripts/new-service.sh probe-go go
./scripts/new-service.sh probe-kt kotlin
go vet ./services/probe-go/ && go test ./services/probe-go/
grep -q '"probe-go"' services/probe-go/main.go
./gradlew --console=plain -q :services:probe-kt:test :services:probe-kt:ktlintCheck
grep -q 'name: probe-kt' services/probe-kt/deploy/values.yaml
grep -q 'probe_kt' platform/local/ysql/init.sql
if ./scripts/new-service.sh probe-go go 2>/dev/null; then echo "FAIL: overwrote an existing service"; exit 1; fi
if ./scripts/new-service.sh Bad_Name go 2>/dev/null; then echo "FAIL: accepted a bad name"; exit 1; fi
echo "PASS: new Go and Kotlin services build and pass their tests"
