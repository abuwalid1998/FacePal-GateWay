"""Markdown and JSON reports. Every group value gets a row, including those with no data."""
from __future__ import annotations

import math

from . import stats
from .gates import Report, Status


def _num(x: float | None, pct: bool = False, digits: int = 4) -> str:
    if x is None:
        return "–"
    if isinstance(x, float) and math.isnan(x):
        return "no data"
    if pct:
        return f"{x * 100:.{max(digits - 2, 1)}f}%"
    if isinstance(x, float) and 0 < abs(x) < 1e-3:
        return f"{x:.2e}"
    return f"{x:.{digits}g}" if isinstance(x, float) else str(x)


def markdown(r: Report) -> str:
    d = r.dataset
    t = r.targets
    out = [
        "# FaceReader evaluation",
        "",
        f"- Dataset: `{d.name}` ({d.source}; licence: {d.licence})",
        f"- Verdict: **{r.verdict.value}**",
        f"- Match threshold {t.match_threshold}; bounds are one-sided at {t.confidence:.0%}",
        "",
    ]
    if d.synthetic:
        out += ["> **SYNTHETIC data.** This report checks the harness. It says nothing about any model.", ""]
    out += ["## Gates", "", "| Gate | Scope | n | Measured | Bound | Target | Status | Note |",
            "|---|---|---:|---:|---:|---:|---|---|"]
    for g in r.gates:
        if g.status is Status.INFO:
            continue
        out.append(f"| {g.name} | {g.scope} | {g.n:,} | {_num(g.measured)} | {_num(g.bound)} | {_num(g.target)} "
                   f"| {g.status.value} | {g.note} |")
    out += ["", "## Per group", "",
            "Every metric for every group value. FMR inside one group cannot reach 1 in 100,000 on its own; "
            "it is reported, and fails only if errors already exceed the target.", "",
            "| Group | Attempts | First-look success | Impostor pairs | FMR | Genuine pairs | FNMR | Median ms (ref) |",
            "|---|---:|---:|---:|---:|---:|---:|---:|"]
    for g in r.groups:
        out.append(f"| {g.scope} | {g.attempts:,} | {_num(g.first_look, pct=True)} | {g.impostors:,} | {_num(g.fmr)} "
                   f"| {g.genuines:,} | {_num(g.fnmr, pct=True)} | {_num(g.median_ms)} |")
    out += ["", "## Notes", "",
            f"- No false match in {stats.trials_needed(t.false_match_rate, t.confidence):,} impostor comparisons "
            f"is the least evidence for a false match rate of {t.false_match_rate:g}.",
            f"- A group needs {t.min_group_attempts} attempts before its own first-look gate can pass.",
            "- Attack species pass only when every presentation was refused and the kit minimum was shown.", ""]
    return "\n".join(out)


def as_json(r: Report) -> dict:
    def clean(x):
        return None if isinstance(x, float) and math.isnan(x) else x

    return {
        "dataset": {"name": r.dataset.name, "source": r.dataset.source, "licence": r.dataset.licence},
        "verdict": r.verdict.value,
        "gates": [{"name": g.name, "scope": g.scope, "n": g.n, "measured": clean(g.measured), "bound": clean(g.bound),
                   "target": g.target, "status": g.status.value, "note": g.note} for g in r.gates],
        "groups": [{k: clean(v) for k, v in vars(g).items()} for g in r.groups],
    }
