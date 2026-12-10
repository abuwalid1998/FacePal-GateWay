"""Synthetic trial sets for testing the harness itself. They are marked `source: synthetic`, and
the harness never lets a synthetic set pass: its verdict is NOT_EVIDENCE whatever the numbers."""
from __future__ import annotations

import dataclasses
import itertools
import random

from .targets import load_kit, load_targets
from .trials import Attack, Attempt, Comparison, Dataset, TrialSet


def generate(seed: int, impostors: int = 300_000, genuines: int = 20_000, attempts: int = 3000,
             attacks_per_species: int | None = None, false_matches: int = 0, duration_ms: int = 1300,
             groups_only: dict[str, str] | None = None) -> TrialSet:
    rng = random.Random(seed)
    targets = load_targets()
    dims = {d: ((groups_only[d],) if groups_only and d in groups_only else vs) for d, vs in targets.groups.items()}
    combos = [dict(zip(dims, values)) for values in itertools.product(*dims.values())]
    cycle = itertools.cycle(combos)

    comparisons = [Comparison(False, 0.95 if i < false_matches else rng.uniform(0.0, 0.6), next(cycle))
                   for i in range(impostors)]
    comparisons += [Comparison(True, min(1.0, rng.gauss(0.95, 0.02)), next(cycle)) for _ in range(genuines)]
    tries = []
    for i in range(attempts):
        first = rng.random() < 0.995
        tries.append(Attempt(f"s{i:05d}", first, True, 1 if first else 2,
                             max(300, int(rng.gauss(duration_ms, 120))),
                             "ref-mid" if rng.random() < 0.8 else "low-end", next(cycle)))
    attacks = []
    for sp in load_kit(targets):
        count = sp.min_presentations if attacks_per_species is None else attacks_per_species
        attacks += [Attack(sp.id, "synthetic", False, {}) for _ in range(count)]
    return TrialSet(Dataset(f"synthetic-{seed}", "synthetic", "none"), comparisons, tries, attacks)


def let_attack_through(data: TrialSet, species: str) -> TrialSet:
    attacks = list(data.attacks)
    i = next(i for i, a in enumerate(attacks) if a.species == species)
    attacks[i] = dataclasses.replace(attacks[i], passed=True)
    return dataclasses.replace(data, attacks=attacks)


def fail_first_looks(data: TrialSet, dim: str, value: str, rate: float) -> TrialSet:
    rng = random.Random(11)
    out = []
    for a in data.attempts:
        if a.groups.get(dim) == value and rng.random() < rate:
            a = dataclasses.replace(a, first_look=False, attempts=2)
        out.append(a)
    return dataclasses.replace(data, attempts=out)


def rows(data: TrialSet) -> list[dict]:
    """The set as JSON Lines records, dataset header first."""
    d = data.dataset
    out: list[dict] = [{"kind": "dataset", "name": d.name, "source": d.source, "licence": d.licence,
                        "customer_data": False}]
    out += [{"kind": "comparison", "pair": "genuine" if c.genuine else "impostor", "score": c.score,
             "groups": c.groups} for c in data.comparisons]
    out += [{"kind": "attempt", "subject": a.subject, "first_look": a.first_look, "passed": a.passed,
             "attempts": a.attempts, "duration_ms": a.duration_ms, "device": a.device, "groups": a.groups}
            for a in data.attempts]
    out += [{"kind": "attack", "species": a.species, "instrument": a.instrument, "passed": a.passed,
             **({"groups": a.groups} if a.groups else {})} for a in data.attacks]
    return out
