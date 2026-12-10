"""Trains, evaluates and exports the LightGBM baseline (stage S.3).

The export is a directory the model server loads and the registry stores:

    model.txt       LightGBM text model
    metadata.json   name, version, feature set and names, training data, metrics, gates
"""

from __future__ import annotations

import hashlib
import json
import math
from dataclasses import asdict
from datetime import datetime, timezone
from pathlib import Path

import lightgbm as lgb
import numpy as np

from .features import FEATURE_SET, NAMES
from .synthetic import Params, rows

MODEL_NAME = "facepal-risk"
PARAMS = {
    "objective": "binary",
    "learning_rate": 0.05,
    "num_leaves": 15,
    "min_data_in_leaf": 50,
    "feature_fraction": 0.9,
    "bagging_fraction": 0.8,
    "bagging_freq": 1,
    "lambda_l2": 1.0,
    "seed": 11,
    "deterministic": True,
    "force_row_wise": True,
    "num_threads": 1,
    "verbose": -1,
}
ROUNDS = 400
EARLY_STOP = 30
# Release gates for a model trained on synthetic data. Passing them shows the pipeline works;
# it is not evidence about real fraud (the same rule as ml/eval).
GATES = {"roc_auc": 0.95, "recall_at_1pct_fpr": 0.60}
BANDS = [("LOW", 0, 39), ("MEDIUM", 40, 69), ("HIGH", 70, 89), ("CRITICAL", 90, 100)]


def roc_auc(y: np.ndarray, s: np.ndarray) -> float:
    order = np.argsort(s, kind="mergesort")
    ranks = np.empty(len(s))
    ranks[order] = np.arange(1, len(s) + 1)
    # Average ranks over ties.
    _, inverse, counts = np.unique(s, return_inverse=True, return_counts=True)
    sums = np.bincount(inverse, weights=ranks)
    ranks = (sums / counts)[inverse]
    pos = y == 1
    n_pos, n_neg = pos.sum(), (~pos).sum()
    if n_pos == 0 or n_neg == 0:
        return float("nan")
    return float((ranks[pos].sum() - n_pos * (n_pos + 1) / 2) / (n_pos * n_neg))


def average_precision(y: np.ndarray, s: np.ndarray) -> float:
    order = np.argsort(-s, kind="mergesort")
    hits = y[order] == 1
    if hits.sum() == 0:
        return float("nan")
    precision = np.cumsum(hits) / np.arange(1, len(hits) + 1)
    return float(precision[hits].mean())


def recall_at_fpr(y: np.ndarray, s: np.ndarray, fpr: float) -> float:
    neg = np.sort(s[y == 0])[::-1]
    if len(neg) == 0 or (y == 1).sum() == 0:
        return float("nan")
    k = int(math.floor(fpr * len(neg)))
    threshold = neg[k] if k < len(neg) else -np.inf
    return float((s[y == 1] > threshold).mean())


def score_of(p: np.ndarray) -> np.ndarray:
    return np.clip(np.rint(p * 100.0), 0, 100).astype(int)


def band_table(y: np.ndarray, scores: np.ndarray) -> dict:
    out = {}
    for name, lo, hi in BANDS:
        in_band = (scores >= lo) & (scores <= hi)
        out[name] = {
            "genuine_share": float(in_band[y == 0].mean()) if (y == 0).any() else float("nan"),
            "fraud_share": float(in_band[y == 1].mean()) if (y == 1).any() else float("nan"),
        }
    return out


def metrics(y: np.ndarray, p: np.ndarray) -> dict:
    return {
        "payments": int(len(y)),
        "fraud": int(y.sum()),
        "roc_auc": roc_auc(y, p),
        "average_precision": average_precision(y, p),
        "recall_at_1pct_fpr": recall_at_fpr(y, p, 0.01),
        "bands": band_table(y, score_of(p)),
    }


def split(data: list[dict], params: Params) -> tuple[list[dict], list[dict], list[dict]]:
    """By time: train, then validation (early stopping), then test, so nothing leaks backwards."""
    days = params.days
    t_valid = _day(days * 0.65)
    t_test = _day(days * 0.75)
    train = [r for r in data if r["at"] < t_valid]
    valid = [r for r in data if t_valid <= r["at"] < t_test]
    test = [r for r in data if r["at"] >= t_test]
    return train, valid, test


def _day(offset: float) -> str:
    from .synthetic import START
    from datetime import timedelta

    return (START + timedelta(days=offset)).strftime("%Y-%m-%dT%H:%M:%SZ")


def _xy(rs: list[dict]) -> tuple[np.ndarray, np.ndarray]:
    return np.array([r["features"] for r in rs], dtype=np.float64), np.array([r["label"] for r in rs], dtype=np.int64)


def train(out_dir: Path, params: Params = Params(), version: str | None = None) -> dict:
    data = rows(params)
    tr, va, te = split(data, params)
    x_tr, y_tr = _xy(tr)
    x_va, y_va = _xy(va)
    x_te, y_te = _xy(te)
    booster = lgb.train(
        PARAMS,
        lgb.Dataset(x_tr, y_tr, feature_name=NAMES, free_raw_data=False),
        num_boost_round=ROUNDS,
        valid_sets=[lgb.Dataset(x_va, y_va, feature_name=NAMES)],
        callbacks=[lgb.early_stopping(EARLY_STOP, verbose=False)],
    )
    p_te = booster.predict(x_te, num_iteration=booster.best_iteration)
    m = metrics(y_te, p_te)
    gates = {k: {"target": v, "value": m[k], "pass": bool(m[k] >= v)} for k, v in GATES.items()}

    out_dir.mkdir(parents=True, exist_ok=True)
    model_text = booster.model_to_string(num_iteration=booster.best_iteration)
    digest = hashlib.sha256(model_text.encode()).hexdigest()
    meta = {
        "model_name": MODEL_NAME,
        "version": version or f"lgbm-{digest[:12]}",
        "feature_set": FEATURE_SET,
        "features": NAMES,
        "score": "round(100 * probability)",
        "training_data": {"kind": "synthetic", "evidence": "NOT_EVIDENCE", "generator": asdict(params),
                          "train": len(tr), "validation": len(va), "test": len(te)},
        "lightgbm": {"params": PARAMS, "best_iteration": booster.best_iteration, "version": lgb.__version__},
        "metrics": {"test": m},
        "gates": gates,
        "model_sha256": digest,
        "created_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    }
    (out_dir / "model.txt").write_text(model_text, encoding="utf-8")
    (out_dir / "metadata.json").write_text(json.dumps(meta, indent=2, sort_keys=True), encoding="utf-8")
    return meta
