#!/usr/bin/env python3
"""App Links and Universal Links for FacePal's payment link host (stage P.3).

A payment link https://<link host>/r/<id> opens the customer's bank app only if the link host
publishes which apps may open it. This writes those files from each bank's `apps:` block in
tenants/*.yaml: synthetic (sandbox) banks go to the sandbox link host, real banks to production.

  scripts/app-links.py          write platform/edge/link-host/<env>/.well-known/*
  scripts/app-links.py --check  fail if they differ from tenants/ (CI)
"""
import json
import pathlib
import re
import sys

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "platform/edge/link-host"
PACKAGE = re.compile(r"^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$")
APP_ID = re.compile(r"^[A-Z0-9]{10}\.[A-Za-z0-9.-]+$")
DIGEST = re.compile(r"^[0-9a-f]{64}$")


def apps():
    out = {"production": {"android": [], "ios": []}, "sandbox": {"android": [], "ios": []}}
    for path in sorted((ROOT / "tenants").glob("*.yaml")):
        t = yaml.safe_load(path.read_text()) or {}
        env = "sandbox" if t.get("synthetic") else "production"
        a = (t.get("apps") or {}).get("android")
        if a:
            digests = [str(d).lower().replace(":", "") for d in a.get("signing_cert_sha256", [])]
            if not PACKAGE.match(a.get("package", "")) or not digests or not all(DIGEST.match(d) for d in digests):
                sys.exit(f"{path.name}: apps.android needs a package and hex SHA-256 signing certificate digests")
            out[env]["android"].append({
                "relation": ["delegate_permission/common.handle_all_urls"],
                "target": {
                    "namespace": "android_app",
                    "package_name": a["package"],
                    "sha256_cert_fingerprints": [":".join(d[i:i + 2] for i in range(0, 64, 2)).upper() for d in digests],
                },
            })
        i = (t.get("apps") or {}).get("ios")
        if i:
            if not APP_ID.match(i.get("app_id", "")):
                sys.exit(f"{path.name}: apps.ios.app_id must be <team ID>.<bundle ID>")
            out[env]["ios"].append(i["app_id"])
    return out


def files():
    result = {}
    for env, a in apps().items():
        base = OUT / env / ".well-known"
        result[base / "assetlinks.json"] = json.dumps(a["android"], indent=2) + "\n"
        aasa = {"applinks": {"details": [{"appIDs": sorted(a["ios"]), "components": [{"/": "/r/*", "comment": "FacePal payment links"}]}] if a["ios"] else []}}
        result[base / "apple-app-site-association"] = json.dumps(aasa, indent=2) + "\n"
    return result


def main():
    check = "--check" in sys.argv[1:]
    stale = []
    for path, text in files().items():
        if check:
            if not path.exists() or path.read_text() != text:
                stale.append(str(path.relative_to(ROOT)))
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text)
    if stale:
        sys.exit("link host files are out of date; run scripts/app-links.py: " + ", ".join(stale))


if __name__ == "__main__":
    main()
