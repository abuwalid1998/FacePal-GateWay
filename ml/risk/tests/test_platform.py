"""Feast definitions and the Kubeflow pipeline; skipped where those SDKs are not installed."""

import os
import shutil
import subprocess
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest

from facepal_risk.features import SPEC

ROOT = Path(__file__).resolve().parents[2]


def test_feast_repo_serves_the_batch_features(tmp_path, monkeypatch):
    feast = pytest.importorskip("feast")
    pd = pytest.importorskip("pandas")
    now = datetime.now(timezone.utc).replace(microsecond=0)
    stats = tmp_path / "merchant_stats.parquet"
    pd.DataFrame({
        "merchant_id": ["M-1", "M-2"],
        "merchant_fraud_rate_30d": [0.0, 0.25],
        "merchant_age_days": [200.0, 3.0],
        "event_timestamp": [now - timedelta(hours=2)] * 2,
    }).to_parquet(stats)
    decisions = tmp_path / "decisions.parquet"
    pd.DataFrame({"payment_id": ["pay_1"], "event_timestamp": [now - timedelta(hours=1)]}).to_parquet(decisions)
    monkeypatch.setenv("FEAST_OFFLINE", "file")
    monkeypatch.setenv("FEAST_MERCHANT_STATS", str(stats))
    monkeypatch.setenv("FEAST_PAYMENT_DECISIONS", str(decisions))

    repo = tmp_path / "repo"
    repo.mkdir()
    shutil.copy(ROOT / "features" / "feature_repo" / "definitions.py", repo)
    (repo / "feature_store.yaml").write_text(
        "project: facepal_risk\nprovider: local\nregistry: registry.db\n"
        "online_store:\n  type: sqlite\n  path: online.db\n"
        "offline_store:\n  type: file\nentity_key_serialization_version: 3\n"
    )
    sys.path.insert(0, str(repo))
    try:
        import definitions as d  # noqa: PLC0415
    finally:
        sys.path.remove(str(repo))
    store = feast.FeatureStore(repo_path=str(repo))
    store.apply([d.merchant, d.payment, d.merchant_daily_stats, d.payment_decisions, d.risk_model_v1])
    store.materialize(now - timedelta(days=1), now)
    online = store.get_online_features(
        features=store.get_feature_service("risk_model_v1"),
        entity_rows=[{"merchant_id": "M-2"}, {"merchant_id": "M-9"}],
    ).to_dict()
    assert online["merchant_fraud_rate_30d"] == [0.25, None]  # unknown merchants read as -1 in the engine
    assert online["merchant_age_days"] == [3.0, None]

    batch = {f["name"] for f in SPEC["features"] if f["source"] == "batch"}
    assert batch == {f.name for f in d.merchant_daily_stats.features}
    realtime = {f["name"] for f in SPEC["features"] if f["source"] in ("realtime", "request")}
    assert realtime == {f.name for f in d.payment_decisions.features} - {"model_version", "tenant_id"}


def test_kubeflow_pipeline_compiles(tmp_path):
    pytest.importorskip("kfp")
    out = tmp_path / "p.yaml"
    subprocess.run([sys.executable, str(ROOT / "pipelines" / "risk_training.py"), "--out", str(out)], check=True,
                   env={**os.environ})
    text = out.read_text()
    assert "facepal-risk-training" in text
    assert text.count("- facepal_risk") == 2 and "register" in text and "train" in text
