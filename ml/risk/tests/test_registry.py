import json
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest
import yaml

from facepal_risk.__main__ import main
from facepal_risk.registry import MlflowClient, RegistryError, Rollout, promote, register, shadow_report


class FakeMlflow:
    """Enough of the MLflow 2.x registry REST API for the rollout."""

    def __init__(self):
        self.versions, self.aliases, self.auth = {}, {}, []
        fake = self

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def _reply(self, code, body):
                data = json.dumps(body).encode()
                self.send_response(code)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def _body(self):
                n = int(self.headers.get("Content-Length") or 0)
                return json.loads(self.rfile.read(n)) if n else {}

            def do_GET(self):
                u = urllib.parse.urlparse(self.path)
                q = dict(urllib.parse.parse_qsl(u.query))
                if u.path.endswith("model-versions/get"):
                    v = fake.versions.get(q["version"])
                    return self._reply(200, {"model_version": v}) if v else self._reply(404, {"error_code": "NOT_FOUND"})
                self._reply(404, {})

            def do_POST(self):
                fake.auth.append(self.headers.get("Authorization"))
                b, path = self._body(), self.path
                if path.endswith("registered-models/create"):
                    return self._reply(200, {"registered_model": {"name": b["name"]}})
                if path.endswith("model-versions/create"):
                    n = str(len(fake.versions) + 1)
                    fake.versions[n] = {"version": n, "source": b["source"], "tags": b["tags"]}
                    return self._reply(200, {"model_version": fake.versions[n]})
                if path.endswith("model-versions/set-tag"):
                    tags = [t for t in fake.versions[b["version"]]["tags"] if t["key"] != b["key"]]
                    fake.versions[b["version"]]["tags"] = tags + [{"key": b["key"], "value": b["value"]}]
                    return self._reply(200, {})
                if path.endswith("registered-models/alias"):
                    fake.aliases[b["alias"]] = b["version"]
                    return self._reply(200, {})
                self._reply(404, {})

            def do_DELETE(self):
                q = dict(urllib.parse.parse_qsl(urllib.parse.urlparse(self.path).query))
                fake.aliases.pop(q["alias"], None)
                self._reply(200, {})

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"


@pytest.fixture
def mlflow():
    f = FakeMlflow()
    yield f
    f.server.shutdown()


def test_registry_to_shadow_to_canary_to_live(mlflow, model_dir, tmp_path):
    client = MlflowClient(mlflow.url, token="t-from-vault")
    rollout = Rollout(tmp_path / "models.yaml")
    v = register(client, model_dir, "s3://facepal-models/risk/lgbm-test")
    assert v == "1" and mlflow.auth[-1] == "Bearer t-from-vault"

    with pytest.raises(RegistryError, match="only the version in shadow"):
        promote(client, rollout, "canary", v)
    doc = promote(client, rollout, "shadow", v)
    assert doc["shadow"]["version"] == "lgbm-test" and mlflow.aliases["shadow"] == "1"
    with pytest.raises(RegistryError, match="shadow report"):
        promote(client, rollout, "canary", v)

    client.set_tag("facepal-risk", v, "shadow_report", "pass")
    doc = promote(client, rollout, "canary", v)
    assert doc["canary"]["percent"] == 10 and doc["shadow"] is None and "shadow" not in mlflow.aliases
    on_disk = yaml.safe_load(rollout.path.read_text())
    assert on_disk["canary"]["storage_uri"] == "s3://facepal-models/risk/lgbm-test"
    assert rollout.path.read_text().startswith("# The risk models KServe serves")

    doc = promote(client, rollout, "complete")
    assert doc["live"]["version"] == "lgbm-test" and doc["canary"] is None
    assert mlflow.aliases["live"] == "1" and "canary" not in mlflow.aliases
    with pytest.raises(RegistryError, match="no canary"):
        promote(client, rollout, "rollback")


def test_a_failed_model_never_reaches_shadow(mlflow, model_dir, tmp_path):
    client = MlflowClient(mlflow.url)
    meta = json.loads((model_dir / "metadata.json").read_text())
    meta["gates"]["roc_auc"]["pass"] = False
    bad = tmp_path / "bad"
    bad.mkdir()
    (bad / "metadata.json").write_text(json.dumps(meta))
    v = register(client, bad, "s3://x")
    with pytest.raises(RegistryError, match="release gates"):
        promote(client, Rollout(tmp_path / "m.yaml"), "shadow", v)


def test_rollback_drops_only_the_canary(mlflow, model_dir, tmp_path):
    client = MlflowClient(mlflow.url)
    rollout = Rollout(tmp_path / "m.yaml")
    rollout.write({"live": {"version": "old", "registry_version": "0", "sha256": "x", "storage_uri": "s3://old"},
                   "canary": None, "shadow": None})
    v = register(client, model_dir, "s3://new")
    promote(client, rollout, "shadow", v)
    client.set_tag("facepal-risk", v, "shadow_report", "pass")
    promote(client, rollout, "canary", v)
    doc = promote(client, rollout, "rollback")
    assert doc["live"]["version"] == "old" and doc["canary"] is None


def _log(n, **kw):
    base = {"type": "SHADOW_SCORED", "band": "LOW", "shadow_band": "LOW", "shadow_latency_ms": 8}
    return [dict(base, **kw) for _ in range(n)]


def test_shadow_report():
    good = _log(990) + _log(10, band="HIGH", shadow_band="HIGH")
    r = shadow_report(good)
    assert r["pass"] and r["band_agreement"] == 1.0
    assert not shadow_report(good[:500])["pass"]  # too few payments
    assert not shadow_report(_log(1000, shadow_latency_ms=45))["checks"]["p95_ms"]["pass"]
    assert not shadow_report(_log(990) + _log(10, shadow_error="timeout"))["pass"]
    flood = _log(970) + _log(10, band="HIGH", shadow_band="HIGH") + _log(20, shadow_band="HIGH")
    assert not shadow_report(flood)["checks"]["alert_ratio"]["pass"]


def test_cli_shadow_report_sets_the_tag(mlflow, model_dir, tmp_path, capsys):
    v = register(MlflowClient(mlflow.url), model_dir, "s3://m")
    log = tmp_path / "d.jsonl"
    log.write_text("\n".join(json.dumps(x) for x in _log(1000)))
    assert main(["shadow-report", "--log", str(log), "--version", v, "--mlflow", mlflow.url]) == 0
    assert {"key": "shadow_report", "value": "pass"} in mlflow.versions[v]["tags"]
    assert main(["promote", "complete", "--mlflow", mlflow.url, "--rollout", str(tmp_path / "r.yaml")]) == 1
