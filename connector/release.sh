#!/usr/bin/env bash
# Builds, packages and signs a connector release (stage O.5, ADR-0019).
#
#   connector/release.sh VERSION OUT_DIR
#
# COSIGN_KEY   the release key: a KMS reference in CI (gcpkms://..., awskms://..., hashivault://...);
#              a key file generated at test time in tests. Never a committed file.
# COSIGN_TLOG  "false" leaves the signature out of Sigstore's public log (tests, air-gapped builds).
#
# A bank checks a release before installing it, with FacePal's published release key:
#   cosign verify-blob --key facepal-release.pub --bundle X.tar.gz.bundle X.tar.gz
set -euo pipefail
die() { echo "release: $*" >&2; exit 1; }
version=${1:-}; out=${2:-}
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$ ]] || die "usage: release.sh VERSION OUT_DIR (VERSION like 1.2.3)"
[[ -n $out ]] || die "usage: release.sh VERSION OUT_DIR"
[[ -n ${COSIGN_KEY:-} ]] || die "COSIGN_KEY is required: releases are always signed"
command -v cosign >/dev/null || die "cosign is not installed"
root=$(cd "$(dirname "$0")/.." && pwd)
mkdir -p "$out"
out=$(cd "$out" && pwd)
arch=$(go env GOARCH)
name=facepal-connector-$version-linux-$arch
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
mkdir "$stage/$name"

# cgo: PKCS#11 loads the bank's HSM module at run time.
(cd "$root" && CGO_ENABLED=1 GOOS=linux go build -trimpath -buildvcs=false \
  -ldflags "-s -w -X main.version=$version" -o "$stage/$name/facepal-connector" ./connector/cmd/facepal-connector)
cp "$root/connector/README.md" "$stage/$name/README.md"
# Reproducible archive: fixed order, owners and times.
tar --sort=name --owner=0 --group=0 --numeric-owner --mtime="@${SOURCE_DATE_EPOCH:-0}" -C "$stage" -cf - "$name" |
  gzip -n >"$out/$name.tar.gz"
(cd "$out" && sha256sum "$name.tar.gz" >"$name.tar.gz.sha256")
if ! log=$(cosign sign-blob --yes --key "$COSIGN_KEY" --tlog-upload="${COSIGN_TLOG:-true}" \
  --output-signature "$out/$name.tar.gz.sig" --bundle "$out/$name.tar.gz.bundle" "$out/$name.tar.gz" 2>&1); then
  echo "$log" >&2
  die "signing failed"
fi
echo "$out/$name.tar.gz"
