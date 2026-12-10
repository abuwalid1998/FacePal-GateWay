"""Turns a trial set into gate results: overall, per group and per attack species.

A gate passes only when its one-sided confidence bound clears the target. Group rows are always
reported; a group's own gate needs at least `min_group_attempts` attempts to pass. Metrics that a
group's sample can never settle (a 1 in 100,000 false match rate inside one age band) are
reported as INFO and fail only if errors already exceed the target.
"""
from __future__ import annotations

import enum
import math
from collections import defaultdict
from dataclasses import dataclass, field

from . import stats
from .targets import Species, Targets
from .trials import Attempt, Comparison, TrialSet


class Status(enum.Enum):
    PASS = "PASS"
    FAIL = "FAIL"
    INSUFFICIENT_DATA = "INSUFFICIENT_DATA"
    INFO = "INFO"
    NOT_EVIDENCE = "NOT_EVIDENCE"


@dataclass(frozen=True)
class Gate:
    name: str
    scope: str
    n: int
    measured: float
    bound: float | None
    target: float | None
    status: Status
    note: str = ""


@dataclass(frozen=True)
class GroupRow:
    scope: str
    attempts: int
    first_look: float
    impostors: int
    fmr: float
    genuines: int
    fnmr: float
    median_ms: float


@dataclass
class Report:
    dataset: object
    targets: Targets
    gates: list[Gate] = field(default_factory=list)
    groups: list[GroupRow] = field(default_factory=list)
    verdict: Status = Status.INSUFFICIENT_DATA


def _fmr_gate(comps: list[Comparison], t: Targets, scope: str, gated: bool) -> Gate:
    impostors = [c for c in comps if not c.genuine]
    n = len(impostors)
    k = sum(1 for c in impostors if c.score >= t.match_threshold)
    measured = k / n if n else math.nan
    bound = stats.upper_bound(k, n, t.confidence)
    if n and measured > t.false_match_rate:
        status = Status.FAIL
    elif not gated:
        status = Status.INFO
    elif n and bound <= t.false_match_rate:
        status = Status.PASS
    else:
        status = Status.INSUFFICIENT_DATA
    note = f"{k} false matches; {stats.trials_needed(t.false_match_rate, t.confidence):,} error-free comparisons settle the target"
    return Gate("false_match_rate", scope, n, measured, bound, t.false_match_rate, status, note)


def _first_look_gate(attempts: list[Attempt], t: Targets, scope: str) -> Gate:
    n = len(attempts)
    k = sum(1 for a in attempts if a.first_look)
    measured = k / n if n else math.nan
    bound = stats.lower_bound(k, n, t.confidence)
    if n < t.min_group_attempts:
        status = Status.INSUFFICIENT_DATA
    elif measured < t.first_look_success:
        status = Status.FAIL
    elif bound >= t.first_look_success:
        status = Status.PASS
    else:
        status = Status.INSUFFICIENT_DATA
    return Gate("first_look_success", scope, n, measured, bound, t.first_look_success, status)


def _scopes(t: Targets):
    for dim, values in t.groups.items():
        for value in values:
            yield dim, value, f"{dim}={value}"


def evaluate(data: TrialSet, t: Targets, kit: tuple[Species, ...]) -> Report:
    report = Report(dataset=data.dataset, targets=t)
    gates = report.gates

    # Overall
    gates.append(_fmr_gate(data.comparisons, t, "all", gated=True))
    gates.append(_first_look_gate(data.attempts, t, "all"))
    ref = [a.duration_ms for a in data.attempts if a.device == t.reference_device]
    med = stats.median(ref)
    if len(ref) < t.min_group_attempts:
        status = Status.INSUFFICIENT_DATA
    else:
        status = Status.PASS if med <= t.median_duration_ms else Status.FAIL
    gates.append(Gate("median_duration_ms", f"device={t.reference_device}", len(ref), med, None,
                      t.median_duration_ms, status, f"p95 {stats.percentile(ref, 95):.0f} ms"))
    genuine = [c for c in data.comparisons if c.genuine]
    misses = sum(1 for c in genuine if c.score < t.match_threshold)
    gates.append(Gate("false_non_match_rate", "all", len(genuine), misses / len(genuine) if genuine else math.nan,
                      stats.upper_bound(misses, len(genuine), t.confidence), None, Status.INFO))

    # Per group: every value of every dimension gets a row, with or without data.
    by_comp: dict[str, list[Comparison]] = defaultdict(list)
    by_att: dict[str, list[Attempt]] = defaultdict(list)
    for c in data.comparisons:
        for dim, value in c.groups.items():
            by_comp[f"{dim}={value}"].append(c)
    for a in data.attempts:
        for dim, value in a.groups.items():
            by_att[f"{dim}={value}"].append(a)
    first_look: dict[str, dict[str, float]] = defaultdict(dict)
    for dim, value, scope in _scopes(t):
        comps, atts = by_comp[scope], by_att[scope]
        fl = _first_look_gate(atts, t, scope)
        gates.append(fl)
        gates.append(_fmr_gate(comps, t, scope, gated=False))
        if fl.n >= t.min_group_attempts:
            first_look[dim][value] = fl.measured
        imp = [c for c in comps if not c.genuine]
        gen = [c for c in comps if c.genuine]
        report.groups.append(GroupRow(
            scope, len(atts), fl.measured,
            len(imp), sum(1 for c in imp if c.score >= t.match_threshold) / len(imp) if imp else math.nan,
            len(gen), sum(1 for c in gen if c.score < t.match_threshold) / len(gen) if gen else math.nan,
            stats.median([a.duration_ms for a in atts if a.device == t.reference_device]),
        ))
    for dim in t.groups:
        rates = first_look.get(dim, {})
        if len(rates) < 2:
            gates.append(Gate("first_look_gap", dim, len(rates), math.nan, None, t.max_first_look_gap,
                              Status.INSUFFICIENT_DATA, "fewer than two groups with enough attempts"))
            continue
        best, worst = max(rates, key=rates.get), min(rates, key=rates.get)
        gap = rates[best] - rates[worst]
        gates.append(Gate("first_look_gap", dim, len(rates), gap, None, t.max_first_look_gap,
                          Status.PASS if gap <= t.max_first_look_gap else Status.FAIL, f"best {best}, worst {worst}"))

    # Attack kit: every presentation of every species must be refused.
    for sp in kit:
        shown = [a for a in data.attacks if a.species == sp.id]
        through = sum(1 for a in shown if a.passed)
        if through:
            status = Status.FAIL
        elif len(shown) < sp.min_presentations:
            status = Status.INSUFFICIENT_DATA
        else:
            status = Status.PASS
        gates.append(Gate("attack_kit", f"species={sp.id}", len(shown), through / len(shown) if shown else math.nan,
                          stats.upper_bound(through, len(shown), t.confidence), 0.0, status,
                          f"{sp.kind}; at least {sp.min_presentations} presentations"))

    gated = [g.status for g in gates if g.status is not Status.INFO]
    if Status.FAIL in gated or any(g.status is Status.FAIL for g in gates):
        report.verdict = Status.FAIL
    elif Status.INSUFFICIENT_DATA in gated:
        report.verdict = Status.INSUFFICIENT_DATA
    else:
        report.verdict = Status.PASS
    if data.dataset.synthetic:
        report.verdict = Status.NOT_EVIDENCE
    return report
