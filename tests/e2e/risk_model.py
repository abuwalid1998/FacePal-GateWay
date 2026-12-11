"""A fixed risk model for the end-to-end tests (stage S, ADR-0024).

The synthetic baseline (`facepal_risk train`) reacts strongly to the hour: its `night` feature
can move the same payment by more than 50 points. A test that expects a band would then pass by
day and fail by night. This model reads one feature the test controls, the deepfake score in the
phone's evidence, and ignores the rest, so every band in tests/e2e/risk_test.go comes from the
rules plus a known model share:

    deepfake_score < 0.04          probability 0.05   (5 points: everyday payments)
    0.04 <= deepfake_score < 0.07  probability 0.20   (20 points)
    deepfake_score >= 0.07         probability 0.60   (60 points; sbkb allows up to 0.10)

It is a real LightGBM model with the real feature set, served by the real model server, so the
engine's V2 call, contributions and reasons are exercised. The baseline's own quality is tested
in ml/risk. Synthetic, NOT_EVIDENCE.

    PYTHONPATH=ml/risk python tests/e2e/risk_model.py --out DIR --version lgbm-e2e
"""

from __future__ import annotations

import argparse
import hashlib
import json
from datetime import datetime, timezone
from pathlib import Path

import lightgbm as lgb
import numpy as np

from facepal_risk.features import FEATURE_SET, NAMES
from facepal_risk.train import MODEL_NAME

DEEPFAKE = NAMES.index("deepfake_score")
# (lowest deepfake score in the step, probability); the steps' rows are evenly spaced.
STEPS = [(0.0, 0.05), (0.04, 0.20), (0.07, 0.60)]
ROWS_PER_STEP = 20_000


def dataset() -> tuple[np.ndarray, np.ndarray]:
    """Every other feature is constant, so the trees can only split on the deepfake score; every
    part of a step holds exactly its probability's share of positives, so the fit converges to it."""
    xs, ys = [], []
    bounds = [s[0] for s in STEPS[1:]] + [0.10]
    for (low, p), high in zip(STEPS, bounds):
        x = np.zeros((ROWS_PER_STEP, len(NAMES)))
        x[:, DEEPFAKE] = np.linspace(low, high, ROWS_PER_STEP, endpoint=False)
        i = np.arange(ROWS_PER_STEP)
        y = np.floor((i + 1) * p) - np.floor(i * p)  # positives evenly spaced: every bin has rate p
        xs.append(x)
        ys.append(y)
    return np.vstack(xs), np.concatenate(ys)


def build(out_dir: Path, version: str) -> dict:
    x, y = dataset()
    params = {"objective": "binary", "learning_rate": 0.5, "num_leaves": 4, "min_data_in_leaf": 1000,
              "deterministic": True, "force_row_wise": True, "seed": 3, "verbose": -1}
    booster = lgb.train(params, lgb.Dataset(x, y, feature_name=NAMES), num_boost_round=60)
    # The probabilities the tests rely on, checked before the model is written.
    for low, p in STEPS:
        probe = np.zeros((1, len(NAMES)))
        probe[0, DEEPFAKE] = low + 0.01
        got = float(booster.predict(probe)[0])
        if round(100 * got) != round(100 * p):
            raise SystemExit(f"e2e model: deepfake {low + 0.01:.2f} gives {got:.4f}, want {p}")
    text = booster.model_to_string()
    meta = {
        "model_name": MODEL_NAME,
        "version": version,
        "feature_set": FEATURE_SET,
        "features": NAMES,
        "score": "round(100 * probability)",
        "training_data": {"kind": "e2e-fixed", "evidence": "NOT_EVIDENCE",
                          "steps": [{"deepfake_from": low, "probability": p} for low, p in STEPS]},
        "lightgbm": {"params": params, "version": lgb.__version__},
        "model_sha256": hashlib.sha256(text.encode()).hexdigest(),
        "created_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    }
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "model.txt").write_text(text, encoding="utf-8")
    (out_dir / "metadata.json").write_text(json.dumps(meta, indent=2, sort_keys=True), encoding="utf-8")
    return meta


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--version", default="lgbm-e2e")
    a = ap.parse_args()
    print(json.dumps({"version": build(a.out, a.version)["version"]}))
