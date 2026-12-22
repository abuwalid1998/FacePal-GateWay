"""platform/charts/risk-model rendered with helm (ADR-0054); skipped where helm is not installed."""

import shutil
import subprocess
from pathlib import Path

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[3]
CHART = ROOT / "platform/charts/risk-model"
HELM = shutil.which("helm")
pytestmark = pytest.mark.skipif(HELM is None, reason="helm not installed")


def render(*args):
    out = subprocess.run([HELM, "template", "rm", str(CHART), *args], capture_output=True, text=True)
    return out.returncode, [d for d in yaml.safe_load_all(out.stdout) if d], out.stderr


def isvcs(docs):
    return {d["metadata"]["name"]: d for d in docs if d["kind"] == "InferenceService"}


def test_W4_16_every_model_answers_only_through_the_workload_proxy():
    code, docs, err = render("-f", str(CHART / "ci/canary-values.yaml"))
    assert code == 0, err
    models = isvcs(docs)
    assert set(models) == {"risk-model", "risk-model-canary", "risk-model-shadow"}
    for name, d in models.items():
        assert d["metadata"]["annotations"]["serving.kserve.io/deploymentMode"] == "RawDeployment", name
        p = d["spec"]["predictor"]
        assert "canaryTrafficPercent" not in p, name
        assert p["serviceAccountName"] == "risk-model", name  # SVID spiffe://<td>/ns/ml/sa/risk-model
        proxy, model = p["containers"]
        # KServe's Service sends port 80 to the first container's first port.
        assert proxy["name"] == "workload-proxy" and proxy["ports"][0]["containerPort"] == 8443, name
        assert {"name": "WORKLOAD_TLS_DIR", "value": "/svid"} in proxy["env"], name
        assert model["name"] == "kserve-container" and model["args"][-2:] != ["--host", "0.0.0.0"], name
        assert model["args"][model["args"].index("--host") + 1] == "127.0.0.1", name
        assert "ports" not in model, name
        helper = p["initContainers"][0]
        assert helper["name"] == "spiffe-helper" and helper["restartPolicy"] == "Always", name
        assert {"name": "spiffe-workload-api", "csi": {"driver": "csi.spiffe.io", "readOnly": True}} in p["volumes"], name
    policy = next(d for d in docs if d["kind"] == "NetworkPolicy")
    assert policy["spec"]["policyTypes"] == ["Ingress", "Egress"]
    assert [[p["port"] for p in e["ports"]] for e in policy["spec"]["egress"]] == [[53, 53], [443]]
    assert policy["spec"]["ingress"] == [{
        "from": [{"namespaceSelector": {"matchLabels": {"facepal.io/zone": "cell"}},
                  "podSelector": {"matchLabels": {"app.kubernetes.io/name": "risk-engine"}}}],
        "ports": [{"port": 8443, "protocol": "TCP"}],
    }]


def test_S6_every_pod_fetches_its_reviewed_model_with_facepals_own_image():
    code, docs, err = render("-f", str(CHART / "ci/canary-values.yaml"))
    assert code == 0, err
    entries = yaml.safe_load((CHART / "ci/canary-values.yaml").read_text())
    for name, key in {"risk-model": "live", "risk-model-canary": "canary", "risk-model-shadow": "shadow"}.items():
        p = isvcs(docs)[name]["spec"]["predictor"]
        fetch, model = p["initContainers"][1], p["containers"][1]
        assert fetch["image"] == model["image"], name
        assert fetch["args"] == ["fetch", "--uri", entries[key]["storage_uri"], "--sha256", entries[key]["sha256"],
                                 "--out", model["args"][model["args"].index("--model") + 1]], name
        assert model["volumeMounts"] == [{"name": "model", "mountPath": "/mnt/models", "readOnly": True}], name
        # KServe adds its own, unsigned downloader to a pod with this variable (ADR-0091).
        env = [e["name"] for c in p["containers"] + p["initContainers"] for e in c.get("env", [])]
        assert "STORAGE_URI" not in env, name
    account = next(d for d in docs if d["kind"] == "ServiceAccount")
    assert account["metadata"]["name"] == "risk-model"


def test_S6_the_canary_reports_the_share_the_rollout_file_gives_it():
    code, docs, err = render("-f", str(CHART / "ci/canary-values.yaml"))
    assert code == 0, err
    models = isvcs(docs)
    canary = models["risk-model-canary"]["spec"]["predictor"]["containers"][1]["args"]
    assert canary[canary.index("--traffic-percent") + 1] == "10"
    for name in ("risk-model", "risk-model-shadow"):
        assert "--traffic-percent" not in models[name]["spec"]["predictor"]["containers"][1]["args"]


@pytest.mark.parametrize("percent", ["0", "51", "100"])
def test_S6_a_canary_share_outside_1_to_50_does_not_render(percent):
    code, _, err = render("-f", str(CHART / "ci/canary-values.yaml"), "--set", f"canary.percent={percent}")
    assert code != 0 and "1 to 50" in err


def test_S6_nothing_renders_before_a_model_is_live():
    code, docs, _ = render("-f", str(ROOT / "platform/risk-models/models.yaml"))
    assert code == 0 and docs == []
    code, _, err = render("--set", "canary.version=x")
    assert code != 0
