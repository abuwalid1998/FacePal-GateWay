#!/usr/bin/env python3
"""Fetches what the daily pilot summary reads (stage Z.2, ADR-0087), instead of exporting by hand.

As the bank's pilot reports client (operations.reports_client_id in its tenant file) it reads the
nine reports for the day (`day/`) and since the current rollout step began (`step/`), and the
live rollout (`rollout.json`), from gateway-v1. It only reads. Everything is fetched before
anything is written, so a failed morning leaves no half-filled folder.

  ops/pilot/fetch_reports.py --bank sbka --day 2027-03-10 --out DIR \\
    --gateway https://gateway.facepal.example --token-url https://auth.facepal.example/oauth2/token \\
    --secret-file /vault/secrets/pilot-reports

Then: ops/pilot/pilot_summary.py --bank sbka --day 2027-03-10 --reports DIR --out DIR --rollout DIR/rollout.json
"""
import argparse
import datetime as dt
import json
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

import yaml

from pilot_summary import REPORTS, ROOT, Refused


class NoRedirect(urllib.request.HTTPRedirectHandler):
    """A redirect would carry the token somewhere else."""

    def redirect_request(self, *args):
        return None


OPEN = urllib.request.build_opener(NoRedirect)


def call(url: str, what: str, token: str = "", form: dict | None = None) -> dict:
    host = urllib.parse.urlsplit(url)
    if host.scheme != "https" and host.hostname not in ("127.0.0.1", "localhost"):
        raise Refused(f"{what}: only https")
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    body = urllib.parse.urlencode(form).encode() if form else None
    try:
        with OPEN.open(urllib.request.Request(url, data=body, headers=headers), timeout=30) as r:
            return json.load(r)
    except urllib.error.HTTPError as e:
        # The problem code only: a token endpoint may echo what it was sent.
        try:
            code = json.load(e).get("code", "")
        except (ValueError, AttributeError):
            code = ""
        raise Refused(f"{what}: answered {e.code} {code}".strip()) from None
    except (OSError, ValueError) as e:
        raise Refused(f"{what}: {type(e).__name__}") from None


def fetch(a) -> dict:
    """Every file to write, by its path under the output folder."""
    cohort = (yaml.safe_load(a.cohorts.read_text()).get("banks") or {}).get(a.bank)
    if not cohort:
        raise Refused(f"{a.bank} is not in {a.cohorts}")
    tenant = yaml.safe_load((a.tenants / f"{a.bank}.yaml").read_text())
    client = (tenant.get("operations") or {}).get("reports_client_id")
    if not client:
        raise Refused(f"{a.bank} has no operations.reports_client_id; the bank must agree to it first (ADR-0087)")
    day, since = dt.date.fromisoformat(a.day).isoformat(), str(cohort["since"])
    if since > day:
        raise Refused(f"{a.bank}'s step began on {since}, after {day}")
    answer = call(a.token_url, "token", form={
        "grant_type": "client_credentials", "client_id": client, "client_secret": a.secret_file.read_text().strip()})
    token = answer.get("access_token") or ""
    if not token:
        raise Refused("token: no access_token in the answer")
    base, files = a.gateway.rstrip("/"), {}
    for folder, start in (("day", day), ("step", since)):
        for rid in REPORTS:
            query = urllib.parse.urlencode({"from": start, "to": day, "time_zone": a.time_zone})
            files[f"{folder}/{rid}.json"] = call(f"{base}/v1/reports/{rid}?{query}", rid, token)
    files["rollout.json"] = call(f"{base}/v1/sdk/settings", "rollout", token)
    return files


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--bank", required=True)
    ap.add_argument("--day", required=True, help="yesterday, YYYY-MM-DD")
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--gateway", required=True, help="gateway-v1's address, without /v1")
    ap.add_argument("--token-url", required=True)
    ap.add_argument("--secret-file", required=True, type=Path, help="the client secret, from Vault; never an argument")
    ap.add_argument("--time-zone", default="Asia/Hebron")
    ap.add_argument("--tenants", type=Path, default=ROOT / "tenants")
    ap.add_argument("--cohorts", type=Path, default=ROOT / "ops/pilot/cohorts.yaml")
    a = ap.parse_args(argv)
    try:
        files = fetch(a)
    except (Refused, ValueError, KeyError, OSError) as e:
        print(f"nothing fetched: {e}", file=sys.stderr)
        return 2
    for name, data in files.items():
        path = a.out / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(data, indent=1) + "\n")
    print(f"{len(files)} files in {a.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
