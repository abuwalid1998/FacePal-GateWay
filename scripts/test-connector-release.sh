#!/usr/bin/env bash
# Proves a connector release is signed, that a changed archive fails verification, and that the
# archive's binary installs in sandbox mode on a clean (temporary) root. The key is generated here.
set -euo pipefail
cd "$(dirname "$0")/.."
command -v cosign >/dev/null || { echo "SKIP: cosign is not installed"; [[ ${FACEPAL_REQUIRE_COSIGN:-} != 1 ]]; exit; }
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
export COSIGN_PASSWORD=$(head -c 24 /dev/urandom | base64)
(cd "$work" && cosign generate-key-pair >/dev/null 2>&1)

if COSIGN_KEY= ./connector/release.sh 1.0.0 "$work/out" 2>/dev/null; then echo "FAIL: released without a key"; exit 1; fi
if COSIGN_KEY="$work/cosign.key" ./connector/release.sh v1 "$work/out" 2>/dev/null; then echo "FAIL: accepted a bad version"; exit 1; fi
tarball=$(COSIGN_KEY="$work/cosign.key" COSIGN_TLOG=false ./connector/release.sh 1.0.0 "$work/out")
verify() { cosign verify-blob --key "$work/cosign.pub" --bundle "$tarball.bundle" --insecure-ignore-tlog=true "$1" >/dev/null 2>&1; }
verify "$tarball" || { echo "FAIL: the release does not verify"; exit 1; }
cosign verify-blob --key "$work/cosign.pub" --signature "$tarball.sig" --insecure-ignore-tlog=true "$tarball" >/dev/null 2>&1 ||
  { echo "FAIL: the detached signature does not verify"; exit 1; }
(cd "$(dirname "$tarball")" && sha256sum -c --quiet "$(basename "$tarball").sha256")

cp "$tarball" "$work/tampered.tar.gz"
printf 'x' >>"$work/tampered.tar.gz"
if verify "$work/tampered.tar.gz"; then echo "FAIL: a changed archive verified"; exit 1; fi
(cd "$work" && cosign generate-key-pair --output-key-prefix other >/dev/null 2>&1)
if cosign verify-blob --key "$work/other.pub" --bundle "$tarball.bundle" --insecure-ignore-tlog=true "$tarball" >/dev/null 2>&1; then
  echo "FAIL: verified with another key"; exit 1
fi

# Same inputs, same archive.
again=$(COSIGN_KEY="$work/cosign.key" COSIGN_TLOG=false ./connector/release.sh 1.0.0 "$work/again")
cmp -s "$tarball" "$again" || { echo "FAIL: the archive is not reproducible"; exit 1; }

mkdir "$work/unpacked"
tar -C "$work/unpacked" -xzf "$tarball"
bin=$(echo "$work"/unpacked/facepal-connector-1.0.0-linux-*/facepal-connector)
[[ $("$bin" version) == "facepal-connector 1.0.0" ]] || { echo "FAIL: version"; exit 1; }
"$bin" install --prefix "$work/root" --bank-id sbka --mode sandbox --hsm-slot 0 \
  --orchestrator-url http://127.0.0.1:8085 >/dev/null
for f in opt/facepal-connector/bin/facepal-connector etc/facepal-connector/connector.yaml \
  etc/systemd/system/facepal-connector.service; do
  [[ -e $work/root/$f ]] || { echo "FAIL: $f not installed"; exit 1; }
done
[[ $(stat -c %a "$work/root/var/lib/facepal-connector") == 700 ]] || { echo "FAIL: data directory mode"; exit 1; }
if "$bin" install --prefix "$work/root2" --bank-id sbka --mode live --hsm-slot 0 \
  --orchestrator-url https://core.bank.example --hsm-library /usr/lib/softhsm/libsofthsm2.so >/dev/null 2>&1; then
  echo "FAIL: live mode accepted SoftHSM"; exit 1
fi
echo "PASS: connector release signed, verified, tamper-evident, reproducible and installable"
