"""The pod's own download of its model (ADR-0091), against a local S3 endpoint."""

import hashlib
import json
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest

from facepal_risk.__main__ import main
from facepal_risk.server import RiskModel

MODEL = b"tree\nversion=v4\n"
SHA = hashlib.sha256(MODEL).hexdigest()


@pytest.fixture
def bucket(monkeypatch):
    files = {
        "/facepal-models/risk/7/model.txt": MODEL,
        "/facepal-models/risk/7/metadata.json": json.dumps({"model_sha256": SHA}).encode(),
    }

    class S3(BaseHTTPRequestHandler):
        def do_GET(self):  # noqa: N802
            body = files.get(self.path.split("?")[0])
            self.send_response(200 if body is not None else 404)
            self.send_header("Content-Length", str(len(body or b"")))
            self.end_headers()
            self.wfile.write(body or b"")

        def log_message(self, *args):
            pass

    srv = HTTPServer(("127.0.0.1", 0), S3)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    monkeypatch.setenv("AWS_ENDPOINT_URL_S3", f"http://127.0.0.1:{srv.server_port}")
    monkeypatch.setenv("AWS_REGION", "eu-central-1")
    monkeypatch.setenv("AWS_ACCESS_KEY_ID", "test")
    monkeypatch.setenv("AWS_SECRET_ACCESS_KEY", "test")
    yield files
    srv.shutdown()
    srv.server_close()


def fetch(out, sha=SHA, uri="s3://facepal-models/risk/7"):
    return main(["fetch", "--uri", uri, "--sha256", sha, "--out", str(out)])


def test_S6_the_model_the_rollout_file_names_is_fetched(bucket, tmp_path):
    assert fetch(tmp_path) == 0
    assert (tmp_path / "model.txt").read_bytes() == MODEL
    assert json.loads((tmp_path / "metadata.json").read_text())["model_sha256"] == SHA


def test_S6_a_model_that_is_not_the_reviewed_one_is_never_written(bucket, tmp_path, capsys):
    bucket["/facepal-models/risk/7/model.txt"] = MODEL + b"changed"
    assert fetch(tmp_path) == 1
    assert list(tmp_path.iterdir()) == []
    assert "sha256" in capsys.readouterr().err


def test_S6_metadata_of_another_model_is_refused(bucket, tmp_path):
    bucket["/facepal-models/risk/7/metadata.json"] = json.dumps({"model_sha256": "0" * 64}).encode()
    assert fetch(tmp_path) == 1
    assert list(tmp_path.iterdir()) == []


def test_S6_a_missing_model_or_a_bad_address_stops_the_pod(bucket, tmp_path):
    assert fetch(tmp_path, uri="s3://facepal-models/risk/8") == 1
    assert fetch(tmp_path, uri="https://elsewhere.example/risk/7") == 2
    assert fetch(tmp_path, sha="1111aaaa") == 2
    assert list(tmp_path.iterdir()) == []


def test_S6_a_trained_model_is_served_after_the_fetch(bucket, model_dir, tmp_path):
    for name in ("model.txt", "metadata.json"):
        bucket[f"/facepal-models/risk/7/{name}"] = (model_dir / name).read_bytes()
    sha = json.loads((model_dir / "metadata.json").read_text())["model_sha256"]
    assert fetch(tmp_path, sha=sha) == 0
    assert RiskModel(tmp_path).version == "lgbm-test"
