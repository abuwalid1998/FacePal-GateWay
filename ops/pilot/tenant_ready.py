#!/usr/bin/env python3
"""Is a bank's tenant file ready for production? (stage Z.4, ADR-0057)

A bank is a configuration file (docs/design/techstack.md). This lists what the file still lacks
before the bank goes live; it changes nothing. Exit 0 when ready, 1 with the list otherwise.

  ops/pilot/tenant_ready.py tenants/<id>.yaml
"""
import re
import sys
from decimal import Decimal
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
ID = re.compile(r"^[a-z][a-z0-9]{1,39}$")
# FacePal's defaults; a bank may only be stricter (tenants/sbka.yaml, stage S).
FACE_MIN = {"min_match": "0.90", "min_liveness": "0.90", "min_rppg": "0.60"}
FACE_MAX = {"max_deepfake": "0.10"}
BANDS = {"medium_from": 40, "high_from": 70, "critical_from": 90}
SECRET = re.compile(r"secret|password|private_key|token$", re.IGNORECASE)


def secrets(node, path=""):
    if isinstance(node, dict):
        for k, v in node.items():
            here = f"{path}.{k}" if path else str(k)
            if SECRET.search(str(k)):
                yield here
            yield from secrets(v, here)
    elif isinstance(node, list):
        for i, v in enumerate(node):
            yield from secrets(v, f"{path}[{i}]")


def problems(t: dict, root: Path = ROOT) -> list:
    out = []
    tid = str(t.get("id", ""))
    if not ID.match(tid):
        out.append("id must be lower-case letters and digits, 2 to 40")
    if t.get("synthetic"):
        out.append("synthetic: true marks a sandbox bank; a live bank has synthetic: false")
    cell = t.get("cell")
    cell_file = root / f"platform/cells/{cell}.yaml"
    if not cell or not cell_file.exists():
        out.append(f"cell {cell} has no platform/cells file; add the cell first (make cell)")
    elif yaml.safe_load(cell_file.read_text()).get("site") != t.get("site"):
        out.append(f"site {t.get('site')} is not the site of {cell}")
    url = (t.get("connector") or {}).get("url", "")
    if not url.startswith("https://") or "sandbox" in url or ".test" in url:
        out.append("connector.url must be the bank's live https address, not a sandbox one")
    clients = t.get("clients") or {}
    if not clients.get("mtls_subjects"):
        out.append("clients.mtls_subjects must name the connector's certificate subject")
    if not clients.get("oauth_client_ids"):
        out.append("clients.oauth_client_ids must list the bank's OAuth clients")
    dash = t.get("dashboard") or {}
    if dash.get("client_id") not in (clients.get("oauth_client_ids") or []):
        out.append("dashboard.client_id must be one of clients.oauth_client_ids")
    if not dash.get("actor_keys"):
        out.append("dashboard.actor_keys is empty: gateway-api refuses every action until the BFF's keys are listed")
    reports = (t.get("operations") or {}).get("reports_client_id")
    if reports and (reports not in (clients.get("oauth_client_ids") or []) or reports == dash.get("client_id")):
        out.append("operations.reports_client_id must be one of clients.oauth_client_ids and not the dashboard's (ADR-0087)")
    apps = t.get("apps") or {}
    android, ios = apps.get("android") or {}, apps.get("ios") or {}
    if not (android.get("package") and android.get("signing_cert_sha256")) and not ios.get("app_id"):
        out.append("apps must name the bank's Android or iOS app as attestations name it")
    sdk = t.get("sdk") or {}
    if sdk.get("rollout_percent") != 0:
        out.append("sdk.rollout_percent must start at 0 (staff) for a new bank (ops/pilot/rollout.yaml)")
    if "staff" not in (sdk.get("cohorts") or []):
        out.append("sdk.cohorts must list staff, so the bank's staff pay first while the rollout is 0 (ADR-0058)")
    if sdk.get("fallback", "bank_confirmation") != "bank_confirmation":
        out.append("sdk.fallback must be bank_confirmation during the pilot")
    face = t.get("face_check") or {}
    for k, d in FACE_MIN.items():
        if Decimal(str(face.get(k, d))) < Decimal(d):
            out.append(f"face_check.{k} is below FacePal's default {d}")
    for k, d in FACE_MAX.items():
        if Decimal(str(face.get(k, d))) > Decimal(d):
            out.append(f"face_check.{k} is above FacePal's default {d}")
    bands = ((t.get("risk") or {}).get("bands")) or {}
    for k, d in BANDS.items():
        if int(bands.get(k, d)) > d:
            out.append(f"risk.bands.{k} is looser than FacePal's default {d}")
    out += [f"{p} looks like a secret; secrets live in Vault, never in a tenant file" for p in secrets(t)]
    return out


def main(argv) -> int:
    if len(argv) != 2:
        print(__doc__)
        return 2
    found = problems(yaml.safe_load(Path(argv[1]).read_text()))
    for p in found:
        print(f"- {p}")
    print("ready" if not found else f"{len(found)} to fix before production")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
