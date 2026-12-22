"""Command line for the risk model.

    python -m facepal_risk train --out <dir> [--version v]
    python -m facepal_risk serve --model <dir> [--port 8080] [--host 127.0.0.1] [--traffic-percent n]
    python -m facepal_risk fetch --uri s3://bucket/path --sha256 <hex> --out <dir>
    python -m facepal_risk register --model <dir> --storage-uri s3://... --mlflow <url>
    python -m facepal_risk promote {shadow|canary|complete|rollback} [--version n] --mlflow <url> --rollout <file>
    python -m facepal_risk shadow-report --log <decisions.jsonl> [--version n --mlflow <url>]

The MLflow token comes from MLFLOW_TRACKING_TOKEN, which the Vault agent sets at run time.
Exit codes: 0 done, 1 a gate or check failed, 2 bad input.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="facepal_risk")
    sub = ap.add_subparsers(dest="cmd", required=True)
    t = sub.add_parser("train")
    t.add_argument("--out", required=True, type=Path)
    t.add_argument("--version")
    s = sub.add_parser("serve")
    s.add_argument("--model", required=True)
    s.add_argument("--port", type=int, default=8080)
    s.add_argument("--host", default="127.0.0.1")  # behind the workload proxy (ADR-0054)
    s.add_argument("--traffic-percent", type=int)  # a canary's share (ADR-0054)
    f = sub.add_parser("fetch")  # the pod's init container (ADR-0091)
    f.add_argument("--uri", required=True)
    f.add_argument("--sha256", required=True)
    f.add_argument("--out", required=True, type=Path)
    r = sub.add_parser("register")
    r.add_argument("--model", required=True, type=Path)
    r.add_argument("--storage-uri", required=True)
    r.add_argument("--mlflow", required=True)
    p = sub.add_parser("promote")
    p.add_argument("step", choices=["shadow", "canary", "complete", "rollback"])
    p.add_argument("--version")
    p.add_argument("--mlflow", required=True)
    p.add_argument("--rollout", required=True, type=Path)
    h = sub.add_parser("shadow-report")
    h.add_argument("--log", required=True, type=Path)
    h.add_argument("--version")
    h.add_argument("--mlflow")
    a = ap.parse_args(argv)

    if a.cmd == "serve":
        from . import server

        server.main(a.model, a.port, host=a.host, traffic_percent=a.traffic_percent)
        return 0
    if a.cmd == "fetch":
        from .fetch import FetchError, fetch

        try:
            fetch(a.uri, a.sha256, a.out)
        except FetchError as e:
            print(f"error: {e}", file=sys.stderr)
            return 1
        except ValueError as e:
            print(f"bad input: {e}", file=sys.stderr)
            return 2
        return 0
    if a.cmd == "train":
        from .train import train

        meta = train(a.out, version=a.version)
        print(json.dumps({"version": meta["version"], "gates": meta["gates"]}, indent=2))
        return 0 if all(g["pass"] for g in meta["gates"].values()) else 1

    from .registry import MlflowClient, RegistryError, Rollout, promote, register, shadow_report

    def client(url: str) -> MlflowClient:
        return MlflowClient(url, os.environ.get("MLFLOW_TRACKING_TOKEN"))

    try:
        if a.cmd == "register":
            print(json.dumps({"registry_version": register(client(a.mlflow), a.model, a.storage_uri)}))
        elif a.cmd == "promote":
            print(json.dumps(promote(client(a.mlflow), Rollout(a.rollout), a.step, a.version), indent=2))
        elif a.cmd == "shadow-report":
            lines = [json.loads(x) for x in a.log.read_text(encoding="utf-8").splitlines() if x.strip()]
            report = shadow_report(lines)
            print(json.dumps(report, indent=2))
            if a.mlflow and a.version:
                from .registry import MODEL

                client(a.mlflow).set_tag(MODEL, a.version, "shadow_report", "pass" if report["pass"] else "fail")
            return 0 if report["pass"] else 1
    except RegistryError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    except (OSError, ValueError, KeyError) as e:
        print(f"bad input: {e}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
