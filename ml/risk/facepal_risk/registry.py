"""The MLflow registry and the rollout file (stage S.6).

A model version moves registry -> shadow -> canary -> live:

    register   records the exported model in MLflow with its gates and checksum
    shadow     the version scores every payment beside the live one, but decides nothing
    canary     after a passing shadow report, KServe sends it a share of live traffic
    complete   the canary becomes live (automatic once the canary checks hold)
    rollback   the canary is dropped

Each step changes the MLflow aliases and `platform/risk-models/models.yaml`, which Argo CD turns
into KServe InferenceServices. The file only changes through a reviewed pull request, so moving a
model from shadow into live traffic takes exactly one approval: the fraud lead's review of the
canary pull request (CODEOWNERS). Completion and rollback need none.
"""

from __future__ import annotations

import json
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from pathlib import Path

import yaml

from .features import FEATURE_SET

MODEL = "facepal-risk"
CANARY_PERCENT = 10
SHADOW_MIN_PAYMENTS = 1000
SHADOW_MAX_P95_MS = 30.0
SHADOW_MAX_ERROR_RATE = 0.001
SHADOW_MAX_ALERT_RATIO = 1.5  # the shadow model's High+Critical rate against the live model's


class RegistryError(RuntimeError):
    pass


class MlflowClient:
    """The few MLflow REST calls the rollout needs (MLflow 2.x model registry, aliases)."""

    def __init__(self, base_url: str, token: str | None = None, timeout: float = 10.0) -> None:
        self.base = base_url.rstrip("/") + "/api/2.0/mlflow"
        self.token = token  # from Vault at run time, never from a file in the repository
        self.timeout = timeout

    def _call(self, method: str, path: str, body: dict | None = None, query: dict | None = None) -> dict:
        url = f"{self.base}/{path}"
        if query:
            url += "?" + urllib.parse.urlencode(query)
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(url, data=data, method=method)
        req.add_header("Content-Type", "application/json")
        if self.token:
            req.add_header("Authorization", f"Bearer {self.token}")
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as r:
                return json.loads(r.read() or b"{}")
        except urllib.error.HTTPError as e:
            detail = e.read().decode(errors="replace")[:300]
            if e.code == 400 and "RESOURCE_ALREADY_EXISTS" in detail:
                return {"exists": True}
            raise RegistryError(f"MLflow {method} {path}: {e.code} {detail}") from e

    def ensure_model(self, name: str) -> None:
        self._call("POST", "registered-models/create", {"name": name})

    def create_version(self, name: str, source: str, tags: dict[str, str], description: str) -> str:
        r = self._call("POST", "model-versions/create", {
            "name": name, "source": source, "description": description,
            "tags": [{"key": k, "value": v} for k, v in sorted(tags.items())],
        })
        return str(r["model_version"]["version"])

    def get_version(self, name: str, version: str) -> dict:
        return self._call("GET", "model-versions/get", query={"name": name, "version": version})["model_version"]

    def set_tag(self, name: str, version: str, key: str, value: str) -> None:
        self._call("POST", "model-versions/set-tag", {"name": name, "version": version, "key": key, "value": value})

    def set_alias(self, name: str, alias: str, version: str) -> None:
        self._call("POST", "registered-models/alias", {"name": name, "alias": alias, "version": version})

    def delete_alias(self, name: str, alias: str) -> None:
        self._call("DELETE", "registered-models/alias", query={"name": name, "alias": alias})


def tags_of(v: dict) -> dict[str, str]:
    return {t["key"]: t["value"] for t in v.get("tags", [])}


def register(client: MlflowClient, model_dir: Path, storage_uri: str) -> str:
    """Records an exported model directory, already uploaded to storage_uri."""
    meta = json.loads((model_dir / "metadata.json").read_text(encoding="utf-8"))
    if meta["feature_set"] != FEATURE_SET:
        raise RegistryError(f"feature set {meta['feature_set']} is not {FEATURE_SET}")
    gates_pass = all(g["pass"] for g in meta["gates"].values())
    client.ensure_model(MODEL)
    return client.create_version(
        MODEL,
        storage_uri,
        {
            "facepal_version": meta["version"],
            "feature_set": meta["feature_set"],
            "model_sha256": meta["model_sha256"],
            "gates": "pass" if gates_pass else "fail",
            "training_data": meta["training_data"]["kind"],
        },
        f"LightGBM baseline, {meta['training_data']['kind']} data",
    )


@dataclass
class Rollout:
    path: Path

    def read(self) -> dict:
        doc = yaml.safe_load(self.path.read_text(encoding="utf-8")) if self.path.exists() else None
        return doc or {"live": None, "canary": None, "shadow": None}

    def write(self, doc: dict) -> None:
        header = (
            "# The risk models KServe serves (stage S.6, ADR-0023). Written by\n"
            "# `python -m facepal_risk promote`; every change is a reviewed pull request.\n"
        )
        self.path.parent.mkdir(parents=True, exist_ok=True)
        body = yaml.safe_dump({k: doc.get(k) for k in ("live", "canary", "shadow")}, sort_keys=False)
        self.path.write_text(header + body, encoding="utf-8")


def _entry(client: MlflowClient, version: str) -> tuple[dict, dict]:
    v = client.get_version(MODEL, version)
    t = tags_of(v)
    entry = {
        "version": t["facepal_version"],
        "registry_version": str(v["version"]),
        "sha256": t["model_sha256"],
        "storage_uri": v["source"],
    }
    return entry, t


def promote(client: MlflowClient, rollout: Rollout, step: str, version: str | None = None) -> dict:
    doc = rollout.read()
    if step == "shadow":
        entry, t = _entry(client, _need(version))
        if t.get("gates") != "pass":
            raise RegistryError("the model did not pass its release gates")
        if t.get("feature_set") != FEATURE_SET:
            raise RegistryError("the model was trained on another feature set")
        doc["shadow"] = entry
        client.set_alias(MODEL, "shadow", entry["registry_version"])
    elif step == "canary":
        entry, t = _entry(client, _need(version))
        if not doc.get("shadow") or doc["shadow"]["registry_version"] != entry["registry_version"]:
            raise RegistryError("only the version in shadow can become the canary")
        if t.get("shadow_report") != "pass":
            raise RegistryError("the shadow report has not passed")
        if doc.get("canary"):
            raise RegistryError("a canary is already running; complete or roll it back first")
        doc["canary"] = {**entry, "percent": CANARY_PERCENT}
        doc["shadow"] = None
        client.set_alias(MODEL, "canary", entry["registry_version"])
        client.delete_alias(MODEL, "shadow")
    elif step == "complete":
        if not doc.get("canary"):
            raise RegistryError("there is no canary")
        live = {k: v for k, v in doc["canary"].items() if k != "percent"}
        doc["live"], doc["canary"] = live, None
        client.set_alias(MODEL, "live", live["registry_version"])
        client.delete_alias(MODEL, "canary")
    elif step == "rollback":
        if not doc.get("canary"):
            raise RegistryError("there is no canary")
        doc["canary"] = None
        client.delete_alias(MODEL, "canary")
    else:
        raise RegistryError(f"unknown step {step!r}")
    rollout.write(doc)
    return doc


def _need(version: str | None) -> str:
    if not version:
        raise RegistryError("this step needs a registry version")
    return version


def shadow_report(lines: list[dict]) -> dict:
    """Judges shadow scoring from the risk engine's SHADOW_SCORED decision log events
    (contracts/events/risk_decision_log.avsc): `band` is the live band beside `shadow_band`."""
    n = len(lines)
    errors = sum(1 for r in lines if r.get("shadow_error"))
    ok = [r for r in lines if not r.get("shadow_error")]
    lat = sorted(float(r["shadow_latency_ms"]) for r in ok)
    p95 = lat[min(len(lat) - 1, int(0.95 * len(lat)))] if lat else float("inf")
    alert = {"HIGH", "CRITICAL"}
    live_alerts = sum(1 for r in ok if r["band"] in alert)
    shadow_alerts = sum(1 for r in ok if r["shadow_band"] in alert)
    ratio = (shadow_alerts / live_alerts) if live_alerts else (0.0 if shadow_alerts == 0 else float("inf"))
    agree = sum(1 for r in ok if r["band"] == r["shadow_band"]) / len(ok) if ok else 0.0
    checks = {
        "payments": {"value": n, "target": f">= {SHADOW_MIN_PAYMENTS}", "pass": n >= SHADOW_MIN_PAYMENTS},
        "error_rate": {"value": errors / n if n else 1.0, "target": f"<= {SHADOW_MAX_ERROR_RATE}",
                       "pass": n > 0 and errors / n <= SHADOW_MAX_ERROR_RATE},
        "p95_ms": {"value": p95, "target": f"<= {SHADOW_MAX_P95_MS}", "pass": p95 <= SHADOW_MAX_P95_MS},
        "alert_ratio": {"value": ratio, "target": f"<= {SHADOW_MAX_ALERT_RATIO}", "pass": ratio <= SHADOW_MAX_ALERT_RATIO},
    }
    return {"pass": all(c["pass"] for c in checks.values()), "band_agreement": agree, "checks": checks}
