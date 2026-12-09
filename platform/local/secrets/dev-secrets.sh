#!/bin/sh
# Generates throwaway credentials for the local stack into the dev-secrets volume.
# Nothing here is a real key; the values change every time the volume is recreated.
set -eu
umask 077
cd /run/facepal
gen() { [ -s "$1" ] || head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n' > "$1"; }
gen vault-token
gen grafana-admin-password
gen softhsm-pin
gen softhsm-so-pin
chmod 0444 ./*   # readable by the non-root service users; the volume itself is local only
echo "dev secrets ready"
