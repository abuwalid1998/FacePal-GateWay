"""Synthetic FacePal payments with labelled fraud, for the baseline model (stage S.3).

Nothing here comes from a customer. The data is shaped after the attacks in the BRD's face fraud
list: an account takeover (FF-09) is a new device, a new payee and a large amount, often at
night and in a burst, sometimes after failed face checks. Genuine customers sometimes do each
of those things too, so the model has to weigh them together.

Every row is computed by facepal_risk.features, the same reference the risk engine is tested
against, so training sees exactly what serving computes.
"""

from __future__ import annotations

import random
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from decimal import ROUND_HALF_UP, Decimal

from .features import NAMES, OnlineFeatures, parse_time

START = datetime(2026, 9, 1, tzinfo=timezone.utc)
CHANNELS = ["pos_nfc_qr", "pos_nfc_qr", "pos_nfc_qr", "pos_push", "online", "online"]


@dataclass(frozen=True)
class Params:
    seed: int = 7
    days: int = 60
    customers: int = 3000
    merchants: int = 400
    mule_share: float = 0.05  # merchants that exist to receive stolen money
    payments_per_day: float = 0.5
    takeovers: int = 900  # account takeover episodes over the whole period
    min_match: float = 0.90


def _money(x: float) -> str:
    return str(Decimal(max(x, 1.0)).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP))


def _iso(t: datetime) -> str:
    return t.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _daytime(rng: random.Random, day: datetime) -> datetime:
    # Local daytime in Palestine is about 05:00 to 19:00 UTC; 3% of genuine payments are at night.
    if rng.random() < 0.03:
        hour = rng.uniform(22.0, 27.5) % 24.0
    else:
        hour = min(max(rng.gauss(11.0, 3.5), 4.5), 20.5)
    return day + timedelta(hours=hour)


def events(p: Params) -> list[dict]:
    """Raw events (payments and failed checks), labelled, sorted by time."""
    rng = random.Random(p.seed)
    end = START + timedelta(days=p.days)
    merchants = [f"M-{i:05d}" for i in range(p.merchants)]
    n_mule = max(1, int(p.merchants * p.mule_share))
    mules = merchants[:n_mule]
    honest = merchants[n_mule:]
    # Mule merchants appear part-way through the period.
    mule_from = {m: START + timedelta(days=rng.uniform(5, p.days - 5)) for m in mules}

    out: list[dict] = []

    def face(attack: bool) -> dict:
        # A presentation attack that got through tends to scrape past the thresholds, but genuine
        # customers in poor light do too.
        if attack:
            match = rng.uniform(p.min_match, p.min_match + 0.08)
            deepfake = rng.betavariate(1.5, 4.0) * 0.10
        else:
            match = p.min_match + rng.betavariate(2.0, 1.2) * (0.995 - p.min_match)
            deepfake = rng.betavariate(1.2, 6.0) * 0.10
        return {"match_score": f"{match:.3f}", "min_match": f"{p.min_match:.2f}", "deepfake_score": f"{deepfake:.3f}"}

    customers = []
    for c in range(p.customers):
        fpid = f"fp_syn{c:06d}"
        scale = rng.lognormvariate(3.6, 0.6)  # median spend around 37 ILS
        regulars = rng.sample(honest, rng.randint(4, 15))
        # 15% enrol during the period: a new device, no history and only new payees, like a takeover.
        enrolled = START + timedelta(days=rng.uniform(0, p.days)) if rng.random() < 0.15 else START - timedelta(days=400)
        devices = [(enrolled, f"dev_syn{c:06d}a")]
        if rng.random() < 0.05:  # a genuine phone change
            devices.append((START + timedelta(days=rng.uniform(0, p.days)), f"dev_syn{c:06d}b"))
        customers.append((fpid, scale, regulars, devices))

        day = max(START, enrolled.replace(hour=0, minute=0, second=0, microsecond=0) + timedelta(days=1))
        while day < end:
            for _ in range(_poisson(rng, p.payments_per_day)):
                at = _daytime(rng, day)
                device = [d for since, d in devices if since <= at][-1]
                merchant = rng.choice(regulars) if rng.random() < 0.85 else rng.choice(honest)
                amount = rng.lognormvariate(0, 0.5) * scale
                if rng.random() < 0.04:
                    amount *= rng.uniform(3, 15)  # a genuine big purchase
                for k in range(rng.choices([0, 1, 2], [0.94, 0.045, 0.015])[0]):  # bad light, glasses, a hat
                    out.append({"kind": "failed_check", "at": _iso(at - timedelta(seconds=40 * (k + 1))), "device": device})
                out.append({
                    "kind": "payment", "at": _iso(at), "fpid": fpid, "device": device, "merchant": merchant,
                    "amount": _money(amount), "channel": rng.choice(CHANNELS), "label": 0, "scenario": "genuine",
                    **face(False),
                })
                if rng.random() < 0.04:  # a second item a few minutes later
                    out.append({
                        "kind": "payment", "at": _iso(at + timedelta(minutes=rng.uniform(1, 9))), "fpid": fpid,
                        "device": device, "merchant": merchant, "amount": _money(rng.lognormvariate(0, 0.5) * scale),
                        "channel": rng.choice(CHANNELS), "label": 0, "scenario": "genuine", **face(False),
                    })
            day += timedelta(days=1)

    for k in range(p.takeovers):
        fpid, scale, regulars, own_devices = rng.choice(customers)
        at = START + timedelta(days=rng.uniform(2, p.days - 0.1))
        if rng.random() < 0.4:
            at = at.replace(hour=rng.choice([22, 23, 0, 1, 2]), minute=rng.randint(0, 59))
        device = f"dev_ato{k:05d}"
        on_own_phone = rng.random() < 0.25  # a look-alike relative with the customer's own phone (FF-07)
        if on_own_phone:
            device = [d for since, d in own_devices if since <= at][-1] if own_devices[0][0] <= at else own_devices[0][1]
        elif rng.random() < 0.4:  # a sleeper: the device is enrolled days before, with a small test payment
            first = at - timedelta(days=rng.uniform(1, 10))
            if first > START:
                out.append({
                    "kind": "payment", "at": _iso(first.replace(hour=rng.randint(7, 18))), "fpid": fpid,
                    "device": device, "merchant": rng.choice(regulars), "amount": _money(scale * rng.uniform(0.3, 1.0)),
                    "channel": rng.choice(CHANNELS), "label": 1, "scenario": "account_takeover", **face(True),
                })
        for j in range(rng.choice([0, 0, 1, 2, 3]) if not on_own_phone else 0):  # tries before a check passes
            out.append({"kind": "failed_check", "at": _iso(at - timedelta(minutes=5 * (j + 1))), "device": device})
        live_mules = [m for m in mules if mule_from[m] <= at]
        roll = rng.random()
        payee = rng.choice(live_mules) if live_mules and roll < 0.5 else rng.choice(regulars if roll > 0.85 else honest)
        channel = "online" if rng.random() < 0.5 else rng.choice(CHANNELS)
        for burst in range(rng.choice([1, 1, 2, 3, 4])):
            t = at + timedelta(minutes=burst * rng.uniform(1, 6))
            if t >= end:
                break
            out.append({
                "kind": "payment", "at": _iso(t), "fpid": fpid, "device": device, "merchant": payee,
                "amount": _money(scale * rng.uniform(0.8, 20)), "channel": channel, "label": 1,
                "scenario": "account_takeover", **face(True),
            })

    out.sort(key=lambda e: (e["at"], e["kind"] != "failed_check"))
    return out


def _poisson(rng: random.Random, lam: float) -> int:
    n, threshold, prod = 0, pow(2.718281828459045, -lam), rng.random()
    while prod > threshold:
        n += 1
        prod *= rng.random()
    return n


class _MerchantStats:
    """The daily batch features, as Feast would serve them: computed up to the start of the day."""

    def __init__(self) -> None:
        self.payments: dict[str, list[tuple[datetime, int]]] = {}

    def features(self, merchant: str, at: datetime) -> dict:
        cut = at.replace(hour=0, minute=0, second=0)
        rows = [r for r in self.payments.get(merchant, []) if r[0] < cut]
        if not rows:
            return {"merchant_fraud_rate_30d": -1.0, "merchant_age_days": -1.0}
        window = [lab for t, lab in rows if t >= cut - timedelta(days=30)]
        rate = sum(window) / len(window) if len(window) >= 10 else -1.0
        age = min((cut - rows[0][0]).total_seconds() / 86400.0, 365.0)
        return {"merchant_fraud_rate_30d": rate, "merchant_age_days": float(int(age))}

    def record(self, merchant: str, at: datetime, label: int) -> None:
        self.payments.setdefault(merchant, []).append((at, label))


def rows(p: Params = Params()) -> list[dict]:
    """One row per payment: time, label, scenario and the feature vector."""
    online = OnlineFeatures()
    stats = _MerchantStats()
    out = []
    for e in events(p):
        at = parse_time(e["at"])
        if e["kind"] == "failed_check":
            online.failed_check(e["device"], at)
            continue
        e = {**e, **stats.features(e["merchant"], at)}
        vector = online.score(e)
        stats.record(e["merchant"], at, e["label"])
        out.append({"at": e["at"], "label": e["label"], "scenario": e["scenario"], "features": vector})
    return out


__all__ = ["NAMES", "Params", "events", "rows"]
