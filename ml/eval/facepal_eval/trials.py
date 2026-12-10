"""Trial records: what a FaceReader run on a labelled test set produces (JSON Lines).

The first line describes the dataset; every other line is one trial:

  {"kind": "dataset", "name": "...", "source": "consented_collection", "licence": "...", "customer_data": false}
  {"kind": "comparison", "pair": "genuine"|"impostor", "score": 0.97, "groups": {...}}
  {"kind": "attempt", "subject": "s0001", "first_look": true, "passed": true, "attempts": 1,
   "duration_ms": 1310, "device": "ref-mid", "groups": {...}}
  {"kind": "attack", "species": "print_photo", "instrument": "a4-matte", "passed": false, "groups": {...}}

A trial holds scores, outcomes and coarse group bands only. Unknown fields are refused, so an
image, embedding, template or name cannot travel with the results. Customer data is refused
outright: models are never trained or tuned on it (stage R prompt).
"""
from __future__ import annotations

import json
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from .targets import Targets, load_kit, load_targets

SOURCES = ("licensed", "consented_collection", "synthetic")


class TrialError(ValueError):
    pass


@dataclass(frozen=True)
class Dataset:
    name: str
    source: str
    licence: str

    @property
    def synthetic(self) -> bool:
        return self.source == "synthetic"


@dataclass(frozen=True)
class Comparison:
    genuine: bool
    score: float
    groups: dict[str, str]


@dataclass(frozen=True)
class Attempt:
    subject: str
    first_look: bool
    passed: bool
    attempts: int
    duration_ms: int
    device: str
    groups: dict[str, str]


@dataclass(frozen=True)
class Attack:
    species: str
    instrument: str
    passed: bool
    groups: dict[str, str]


@dataclass(frozen=True)
class TrialSet:
    dataset: Dataset
    comparisons: list[Comparison] = field(default_factory=list)
    attempts: list[Attempt] = field(default_factory=list)
    attacks: list[Attack] = field(default_factory=list)


FIELDS = {
    "dataset": {"kind", "name", "source", "licence", "customer_data"},
    "comparison": {"kind", "pair", "score", "groups"},
    "attempt": {"kind", "subject", "first_look", "passed", "attempts", "duration_ms", "device", "groups"},
    "attack": {"kind", "species", "instrument", "passed", "groups"},
}


def _check_fields(row: dict[str, Any], kind: str) -> None:
    extra = set(row) - FIELDS[kind]
    missing = FIELDS[kind] - set(row) - {"groups"} if kind == "attack" else FIELDS[kind] - set(row)
    if extra:
        raise TrialError(f"unknown field(s) {sorted(extra)}")
    if missing:
        raise TrialError(f"missing field(s) {sorted(missing)}")


def _bool(row: dict[str, Any], key: str) -> bool:
    if not isinstance(row[key], bool):
        raise TrialError(f"{key} must be true or false")
    return row[key]


class _Groups:
    """Validates group bands and shares one dict per distinct combination (sets run to 10^6 rows)."""

    def __init__(self, targets: Targets):
        self.dims = targets.groups
        self.seen: dict[tuple[tuple[str, str], ...], dict[str, str]] = {}

    def __call__(self, raw: Any, required: bool) -> dict[str, str]:
        if raw is None and not required:
            return {}
        if not isinstance(raw, dict):
            raise TrialError("groups must be an object")
        for dim, value in raw.items():
            if dim not in self.dims:
                raise TrialError(f"unknown group dimension {dim}")
            if value not in self.dims[dim]:
                raise TrialError(f"{dim} value {value!r} is not one of {list(self.dims[dim])}")
        if required and set(raw) != set(self.dims):
            raise TrialError(f"groups must give {sorted(self.dims)}")
        key = tuple(sorted(raw.items()))
        return self.seen.setdefault(key, dict(key))


def parse(lines: list[dict[str, Any]], targets: Targets | None = None) -> TrialSet:
    targets = targets or load_targets()
    species = {s.id for s in load_kit(targets)}
    groups = _Groups(targets)
    if not lines or lines[0].get("kind") != "dataset":
        raise TrialError("line 1 must be the dataset record")
    head = lines[0]
    try:
        _check_fields(head, "dataset")
    except TrialError as e:
        raise TrialError(f"line 1: {e}") from None
    if head["customer_data"] is not False:
        raise TrialError("line 1: customer data is never used to train or evaluate models")
    if head["source"] not in SOURCES:
        raise TrialError(f"line 1: source must be one of {SOURCES}")
    out = TrialSet(Dataset(str(head["name"]), head["source"], str(head["licence"])))
    for number, row in enumerate(lines[1:], start=2):
        try:
            kind = row.get("kind")
            if kind not in ("comparison", "attempt", "attack"):
                raise TrialError(f"unknown kind {kind!r}")
            _check_fields(row, kind)
            if kind == "comparison":
                score = row["score"]
                if not isinstance(score, (int, float)) or isinstance(score, bool) or not 0 <= score <= 1:
                    raise TrialError("score must be a number between 0 and 1")
                if row["pair"] not in ("genuine", "impostor"):
                    raise TrialError("pair must be genuine or impostor")
                out.comparisons.append(Comparison(row["pair"] == "genuine", float(score), groups(row["groups"], True)))
            elif kind == "attempt":
                attempts, duration = row["attempts"], row["duration_ms"]
                if not isinstance(attempts, int) or attempts < 1:
                    raise TrialError("attempts must be a whole number from 1")
                if not isinstance(duration, int) or duration < 0:
                    raise TrialError("duration_ms must be a whole number from 0")
                out.attempts.append(Attempt(str(row["subject"]), _bool(row, "first_look"), _bool(row, "passed"),
                                            attempts, duration, str(row["device"]), groups(row["groups"], True)))
            else:
                if row["species"] not in species:
                    raise TrialError(f"species {row['species']!r} is not in the attack kit")
                out.attacks.append(Attack(row["species"], str(row["instrument"]), _bool(row, "passed"),
                                          groups(row.get("groups"), False)))
        except TrialError as e:
            raise TrialError(f"line {number}: {e}") from None
    return out


def load(path: Path, targets: Targets | None = None) -> TrialSet:
    rows = []
    with Path(path).open(encoding="utf-8") as f:
        for number, line in enumerate(f, start=1):
            if line.strip():
                try:
                    rows.append(json.loads(line))
                except json.JSONDecodeError as e:
                    raise TrialError(f"line {number}: not JSON ({e.msg})") from None
    if not rows or rows[0].get("kind") != "dataset":
        raise TrialError("line 1 must be the dataset record")
    return parse(rows, targets)
