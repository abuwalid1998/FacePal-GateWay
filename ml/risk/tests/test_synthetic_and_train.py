import json

import numpy as np
import pytest

from facepal_risk.synthetic import events, rows
from facepal_risk.train import average_precision, recall_at_fpr, roc_auc, score_of
from conftest import SMALL


def test_generation_is_deterministic_and_labelled():
    a, b = rows(SMALL), rows(SMALL)
    assert a == b
    labels = {r["label"] for r in a}
    assert labels == {0, 1}
    share = sum(r["label"] for r in a) / len(a)
    assert 0.005 < share < 0.08


def test_events_hold_no_real_identifiers_or_floats_for_money():
    for e in events(SMALL)[:2000]:
        if e["kind"] == "payment":
            assert e["fpid"].startswith("fp_syn") and e["merchant"].startswith("M-")
            assert isinstance(e["amount"], str) and e["amount"].count(".") == 1 and len(e["amount"].split(".")[1]) == 2


def test_metric_functions_by_hand():
    y = np.array([0, 0, 1, 1])
    assert roc_auc(y, np.array([0.1, 0.4, 0.35, 0.8])) == pytest.approx(0.75)
    assert roc_auc(y, np.array([0.5, 0.5, 0.5, 0.5])) == pytest.approx(0.5)  # ties count half
    assert average_precision(y, np.array([0.1, 0.4, 0.35, 0.8])) == pytest.approx((1 + 2 / 3) / 2)
    y2 = np.array([0] * 100 + [1] * 2)
    s2 = np.concatenate([np.linspace(0, 0.5, 100), [0.9, 0.3]])
    assert recall_at_fpr(y2, s2, 0.01) == pytest.approx(0.5)
    assert list(score_of(np.array([0.0, 0.394, 0.395, 1.0]))) == [0, 39, 40, 100]


def test_trained_model_passes_gates_and_records_what_it_is(model_dir):
    meta = json.loads((model_dir / "metadata.json").read_text())
    assert meta["version"] == "lgbm-test"
    assert meta["feature_set"] == "risk-features/1" and len(meta["features"]) == 15
    assert meta["training_data"]["evidence"] == "NOT_EVIDENCE"
    assert all(g["pass"] for g in meta["gates"].values()), meta["gates"]
    bands = meta["metrics"]["test"]["bands"]
    assert bands["LOW"]["genuine_share"] > 0.98
    assert bands["CRITICAL"]["fraud_share"] + bands["HIGH"]["fraud_share"] > 0.5
    assert len(meta["model_sha256"]) == 64
