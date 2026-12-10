import json
import math
from pathlib import Path

import pytest

from facepal_risk.features import FEATURE_SET, NAMES, OnlineFeatures, load_spec, median, replay
from decimal import Decimal

GOLDEN = Path(__file__).resolve().parents[2] / "features" / "golden.jsonl"


def golden():
    return [json.loads(line) for line in GOLDEN.read_text().splitlines() if line.strip()]


def test_spec_is_ordered_and_unique():
    spec = load_spec()
    assert spec["feature_set"] == FEATURE_SET == "risk-features/1"
    assert len(NAMES) == 15 and len(set(NAMES)) == 15
    assert {f["source"] for f in spec["features"]} == {"request", "realtime", "batch"}


def test_golden_vectors_match_the_reference():
    lines = golden()
    got = replay([line["event"] for line in lines])
    want = [line["expect"] for line in lines if "expect" in line]
    assert len(got) == len(want) == 8
    for g, w in zip(got, want):
        assert set(w) == set(NAMES)
        for name, value in zip(NAMES, g):
            assert value == pytest.approx(w[name], abs=1e-9), name


def test_golden_hand_checked_values():
    v = [dict(zip(NAMES, x)) for x in replay([line["event"] for line in golden()])]
    first, second = v[3], v[4]
    assert first["amount_vs_median_30d"] == -1 and first["payee_new"] == 1 and first["device_age_hours"] == 0
    assert second["amount_vs_median_30d"] == 3.0  # 30.00 against a median of 10.00
    assert second["fpid_payments_10m"] == 1 and second["channel_online"] == 1
    assert second["device_age_hours"] == pytest.approx(5 / 60)
    night = v[5]  # 23:30 UTC is 01:30 in Hebron; two failed checks in the hour before
    assert night["night"] == 1 and night["device_failed_checks_1h"] == 2 and night["amount_vs_median_30d"] == 25.0
    later = v[6]  # the 23:00 failure is 70 minutes old: outside the hour
    assert later["device_failed_checks_1h"] == 1 and later["amount_vs_median_30d"] == pytest.approx(20 / 30)
    month = v[7]  # 08:00 dropped by the 30-day window, 08:05 kept
    assert month["fpid_history_30d"] == 3 and month["amount_vs_median_30d"] == 0.5 and month["device_age_hours"] == 720
    payee = v[1]  # paid M-1 exactly 180 days before: counts as new; 05:30 summer time is night
    assert payee["payee_new"] == 1 and payee["night"] == 1 and v[2]["night"] == 0 and v[2]["payee_new"] == 0


def test_median_and_bad_input():
    assert median([Decimal("1"), Decimal("3"), Decimal("2"), Decimal("10")]) == Decimal("2.5")
    o = OnlineFeatures()
    base = {"at": "2026-12-01T10:00:00Z", "fpid": "f", "device": "d", "merchant": "m", "channel": "online",
            "match_score": "0.95", "min_match": "0.90", "deepfake_score": "0.0"}
    for amount in ("0.00", "-1.00", "1.001"):
        with pytest.raises(ValueError):
            o.score({**base, "amount": amount})
    with pytest.raises(ValueError):
        o.score({**base, "amount": "1.00", "channel": "fax"})
    with pytest.raises(ValueError):
        o.score({**base, "amount": "1.00", "at": "2026-12-01T10:00:00"})  # no zone
    assert math.isclose(o.score({**base, "amount": "9.00"})[0], 1.0)
