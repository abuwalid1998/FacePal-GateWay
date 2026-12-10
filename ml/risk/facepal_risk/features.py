"""Reference implementation of risk-features/1 (ml/features/features.yaml).

The risk engine computes the same features in Kotlin from Redis. Both are checked against
ml/features/golden.jsonl, so training and serving cannot drift apart unnoticed.
"""

from __future__ import annotations

import math
from bisect import insort
from collections import defaultdict, deque
from dataclasses import dataclass, field
from datetime import datetime, timedelta
from decimal import Decimal
from pathlib import Path
from zoneinfo import ZoneInfo

import yaml

SPEC_PATH = Path(__file__).resolve().parents[2] / "features" / "features.yaml"


def load_spec(path: Path = SPEC_PATH) -> dict:
    with open(path, encoding="utf-8") as f:
        spec = yaml.safe_load(f)
    names = [f["name"] for f in spec["features"]]
    if len(names) != len(set(names)):
        raise ValueError("duplicate feature names")
    return spec


SPEC = load_spec()
FEATURE_SET: str = SPEC["feature_set"]
NAMES: list[str] = [f["name"] for f in SPEC["features"]]
CAPS: dict = SPEC["caps"]
TZ = ZoneInfo(SPEC["timezone"])
UNKNOWN = -1.0
CHANNELS = {"pos_nfc_qr", "pos_push", "online"}


def parse_time(text: str) -> datetime:
    t = datetime.fromisoformat(text.replace("Z", "+00:00"))
    if t.tzinfo is None:
        raise ValueError("times need a zone")
    return t


def amount_value(text: str) -> Decimal:
    a = Decimal(text)
    if a <= 0 or a.as_tuple().exponent < -2:
        raise ValueError(f"bad amount {text!r}")
    return a


def median(values: list[Decimal]) -> Decimal:
    s = sorted(values)
    n = len(s)
    mid = n // 2
    return s[mid] if n % 2 else (s[mid - 1] + s[mid]) / 2


@dataclass
class _Fpid:
    payments: deque = field(default_factory=deque)  # (time, amount), oldest first
    payees: dict = field(default_factory=dict)  # merchant -> last time paid


@dataclass
class _Device:
    first_seen: datetime | None = None
    failed: list = field(default_factory=list)  # times, sorted


class OnlineFeatures:
    """Keeps the per-FPID and per-device state the realtime features need."""

    def __init__(self) -> None:
        self._fpids: dict[str, _Fpid] = defaultdict(_Fpid)
        self._devices: dict[str, _Device] = defaultdict(_Device)

    def failed_check(self, device: str, at: datetime) -> None:
        d = self._devices[device]
        if d.first_seen is None:
            d.first_seen = at
        insort(d.failed, at)

    def score(self, p: dict) -> list[float]:
        """Features for payment p from the state before it, then records p."""
        at = parse_time(p["at"])
        amount = amount_value(p["amount"])
        if p["channel"] not in CHANNELS:
            raise ValueError(f"unknown channel {p['channel']!r}")
        fp = self._fpids[p["fpid"]]
        dev = self._devices[p["device"]]

        horizon = at - timedelta(days=CAPS["history_days"])
        while fp.payments and fp.payments[0][0] <= horizon:
            fp.payments.popleft()
        prior = list(fp.payments)
        recent = [a for _, a in prior[-CAPS["history_payments"]:]]

        def count_since(delta: timedelta) -> list[Decimal]:
            since = at - delta
            return [a for t, a in prior if t > since]

        last_24h = count_since(timedelta(hours=24))
        last_paid = fp.payees.get(p["merchant"])
        payee_new = last_paid is None or last_paid <= at - timedelta(days=CAPS["payee_days"])
        if dev.first_seen is None:
            age = 0.0
        else:
            age = min((at - dev.first_seen).total_seconds() / 3600.0, float(CAPS["device_age_hours"]))
        failed = sum(1 for t in dev.failed if at - timedelta(hours=1) < t <= at)
        local_hour = at.astimezone(TZ).hour

        values = {
            "amount_log10": math.log10(1.0 + float(amount)),
            "amount_vs_median_30d": float(amount) / float(median(recent)) if recent else UNKNOWN,
            "fpid_history_30d": float(min(len(prior), CAPS["history_payments"])),
            "device_age_hours": age,
            "payee_new": 1.0 if payee_new else 0.0,
            "fpid_payments_10m": float(len(count_since(timedelta(minutes=10)))),
            "fpid_payments_24h": float(len(last_24h)),
            "fpid_amount_24h_log10": math.log10(1.0 + float(sum(last_24h, Decimal(0)))),
            "device_failed_checks_1h": float(failed),
            "night": 1.0 if local_hour < 6 else 0.0,
            "channel_online": 1.0 if p["channel"] == "online" else 0.0,
            "match_margin": max(0.0, float(p["match_score"]) - float(p["min_match"])),
            "deepfake_score": float(p["deepfake_score"]),
            "merchant_fraud_rate_30d": float(p.get("merchant_fraud_rate_30d", UNKNOWN)),
            "merchant_age_days": float(p.get("merchant_age_days", UNKNOWN)),
        }

        fp.payments.append((at, amount))
        fp.payees[p["merchant"]] = at
        if dev.first_seen is None:
            dev.first_seen = at
        return [values[n] for n in NAMES]


def replay(events: list[dict]) -> list[list[float]]:
    """Runs a golden-file event list; returns the vectors of the payment events."""
    online = OnlineFeatures()
    out = []
    for e in events:
        if e["kind"] == "failed_check":
            online.failed_check(e["device"], parse_time(e["at"]))
        elif e["kind"] == "payment":
            out.append(online.score(e))
        else:
            raise ValueError(f"unknown event kind {e['kind']!r}")
    return out
