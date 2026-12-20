import json
import math
import threading
import urllib.error
import urllib.request

import numpy as np
import pytest

from facepal_risk.features import NAMES
from facepal_risk.server import ModelError, RiskModel, serve


@pytest.fixture(scope="module")
def server(model_dir):
    s = serve(model_dir, host="127.0.0.1", port=0)
    threading.Thread(target=s.serve_forever, daemon=True).start()
    yield f"http://127.0.0.1:{s.server_address[1]}"
    s.shutdown()


def call(url, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method="POST" if data else "GET",
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=5) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read())


GENUINE = [1.6, 1.1, 20, 720, 0, 0, 1, 1.6, 0, 0, 0, 0.06, 0.01, 0.0, 300]
TAKEOVER = [3.2, 25.0, 20, 0.1, 1, 2, 3, 3.3, 2, 1, 1, 0.005, 0.08, 0.3, 20]


def infer_body(rows, dtype="FP64"):
    return {"id": "t1", "inputs": [{"name": "features", "datatype": dtype, "shape": [len(rows), len(NAMES)],
                                    "data": [v for r in rows for v in r]}]}


def test_health_and_metadata(server):
    assert call(f"{server}/v2/health/live") == (200, {"live": True})
    assert call(f"{server}/v2/health/ready")[0] == 200
    assert call(f"{server}/v2/models/facepal-risk/ready")[1]["ready"] is True
    status, meta = call(f"{server}/v2/models/facepal-risk")
    assert status == 200 and meta["versions"] == ["lgbm-test"]
    assert meta["parameters"]["features"] == NAMES and meta["parameters"]["feature_set"] == "risk-features/1"
    assert call(f"{server}/v2/models/other")[0] == 404


def test_infer_scores_and_explains(server):
    status, out = call(f"{server}/v2/models/facepal-risk/infer", infer_body([GENUINE, TAKEOVER]))
    assert status == 200 and out["model_version"] == "lgbm-test" and out["id"] == "t1"
    p = {o["name"]: o for o in out["outputs"]}
    probs = p["probability"]["data"]
    assert probs[0] < 0.2 < 0.7 < probs[1]
    assert p["contributions"]["shape"] == [2, len(NAMES) + 1]
    c = np.array(p["contributions"]["data"]).reshape(2, -1)
    for prob, row in zip(probs, c):  # SHAP values plus bias add up to the log-odds
        assert row.sum() == pytest.approx(math.log(prob / (1 - prob)), abs=1e-6)
    status, out = call(f"{server}/v2/models/facepal-risk/versions/lgbm-test/infer", infer_body([GENUINE], "FP32"))
    assert status == 200


@pytest.mark.parametrize("body", [
    {"inputs": []},
    {"inputs": [{"name": "x", "datatype": "FP64", "shape": [1, 15], "data": GENUINE}]},
    {"inputs": [{"name": "features", "datatype": "INT8", "shape": [1, 15], "data": GENUINE}]},
    {"inputs": [{"name": "features", "datatype": "FP64", "shape": [1, 14], "data": GENUINE[:14]}]},
    {"inputs": [{"name": "features", "datatype": "FP64", "shape": [1, 15], "data": GENUINE[:14]}]},
    {"inputs": [{"name": "features", "datatype": "FP64", "shape": [65, 15], "data": GENUINE * 65}]},
    [1, 2],
])
def test_bad_requests_are_refused(server, body):
    status, out = call(f"{server}/v2/models/facepal-risk/infer", body)
    assert status == 400 and "error" in out


def test_non_finite_values_are_refused(model_dir):
    m = RiskModel(model_dir)
    with pytest.raises(ModelError):
        m.predict(np.array([GENUINE[:-1] + [float("nan")]]))


def test_a_model_for_another_feature_set_does_not_load(model_dir, tmp_path):
    meta = json.loads((model_dir / "metadata.json").read_text())
    meta["feature_set"] = "risk-features/0"
    (tmp_path / "metadata.json").write_text(json.dumps(meta))
    (tmp_path / "model.txt").write_text((model_dir / "model.txt").read_text())
    with pytest.raises(ModelError):
        RiskModel(tmp_path)


# ADR-0054: the risk engine splits the canary; the canary's server says what share it takes,
# from platform/risk-models/models.yaml through the model chart.
def test_S6_the_canary_reports_its_share_in_its_metadata(model_dir):
    assert RiskModel(model_dir, traffic_percent=10).metadata()["parameters"]["traffic_percent"] == 10
    assert "traffic_percent" not in RiskModel(model_dir).metadata()["parameters"]


@pytest.mark.parametrize("bad", [0, 101, -5])
def test_S6_a_share_outside_1_to_100_does_not_start(model_dir, bad):
    with pytest.raises(ModelError):
        RiskModel(model_dir, traffic_percent=bad)


# W4-16 (ADR-0054): in the cluster the server sits behind the workload proxy on the pod's
# loopback, so it binds 127.0.0.1 unless told otherwise.
def test_W4_16_the_server_binds_loopback_by_default(model_dir, monkeypatch):
    import facepal_risk.__main__ as cli
    import facepal_risk.server as srv

    seen = {}
    monkeypatch.setattr(srv, "main", lambda model, port, host, traffic_percent: seen.update(
        host=host, port=port, traffic_percent=traffic_percent))
    assert cli.main(["serve", "--model", str(model_dir)]) == 0
    assert seen == {"host": "127.0.0.1", "port": 8080, "traffic_percent": None}
    cli.main(["serve", "--model", str(model_dir), "--host", "0.0.0.0", "--traffic-percent", "10"])
    assert seen["host"] == "0.0.0.0" and seen["traffic_percent"] == 10


# ASVS 14.3.3: answers name the server but not its Python version.
def test_W4_16_answers_give_away_no_versions(server):
    with urllib.request.urlopen(f"{server}/v2/health/live", timeout=5) as r:
        assert r.headers["Server"] == "facepal-risk-model"
