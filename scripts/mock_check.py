#!/usr/bin/env python3
"""Start a Prism mock for each OpenAPI contract and call every operation once (stage C).

An operation "answers" when Prism routes it: any status except 404 (no route) and 5xx.
Prism validates requests, so a 4xx for a dummy body still proves the route exists.
"""
import json
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request

import yaml

SPECS = ["contracts/openapi/payment-v1.yaml", "contracts/openapi/merchant-v1.yaml", "contracts/openapi/gateway-v1.yaml"]
PRISM = ["npx", "--yes", "@stoplight/prism-cli@5.12.0", "mock", "-p"]
IDS = {"requestId": "rq_01JF8Q2K9D4X7M5N3P2R6S8T0A", "paymentId": "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A",
       "refundId": "ref_01JF8Q2K9D4X7M5N3P2R6S8T0A", "deviceId": "dev_01JF8Q2K9D4X7M5N3P2R6S8TB1",
       "fpid": "fp_01JF8Q2K9D4X7M5N3P2R6S8TC2"}


def wait_up(port: int) -> None:
    for _ in range(120):
        try:
            urllib.request.urlopen(f"http://127.0.0.1:{port}/__health", timeout=1)
            return
        except urllib.error.HTTPError:
            return
        except Exception:
            time.sleep(0.5)
    raise SystemExit(f"prism did not start on {port}")


def main() -> int:
    failures = 0
    for i, spec in enumerate(SPECS):
        port = 4010 + i
        doc = yaml.safe_load(open(spec))
        base = ""  # Prism routes on the paths as written, without the server's base path
        proc = subprocess.Popen(PRISM + [str(port), spec], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            wait_up(port)
            count = 0
            for path, item in doc["paths"].items():
                for method in [m for m in item if m in ("get", "post", "put", "patch", "delete")]:
                    if path.endswith("/events/stream"):
                        continue  # SSE: Prism cannot mock a stream
                    url = base + re.sub(r"\{(\w+)\}", lambda m: IDS.get(m.group(1), "x1"), path)
                    req = urllib.request.Request(f"http://127.0.0.1:{port}{url}", method=method.upper())
                    req.add_header("Authorization", "Bearer sandbox")
                    req.add_header("Idempotency-Key", f"mock-{count}")
                    req.add_header("X-FacePal-Actor", "u_1/OPS")
                    req.add_header("X-FacePal-Checker", "u_2/SUP")
                    if method in ("post", "put", "patch"):
                        req.add_header("Content-Type", "application/json")
                        req.data = json.dumps({}).encode()
                    try:
                        status = urllib.request.urlopen(req, timeout=10).status
                    except urllib.error.HTTPError as e:
                        status = e.code
                    ok = status != 404 and status < 500
                    count += 1
                    if not ok:
                        failures += 1
                        print(f"FAIL {spec} {method.upper()} {path} -> {status}")
            print(f"{spec}: {count} operations answered by the mock")
        finally:
            proc.terminate()
            proc.wait()
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
