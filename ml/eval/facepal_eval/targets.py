"""Release targets (targets.yaml) and the attack kit (ml/attack-kit/kit.yaml)."""
from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

import yaml

EVAL_DIR = Path(__file__).resolve().parent.parent
DEFAULT_TARGETS = EVAL_DIR / "targets.yaml"


@dataclass(frozen=True)
class Targets:
    confidence: float
    match_threshold: float
    first_look_success: float
    false_match_rate: float
    median_duration_ms: float
    max_first_look_gap: float
    reference_device: str
    min_group_attempts: int
    groups: dict[str, tuple[str, ...]]
    kit_path: Path


@dataclass(frozen=True)
class Species:
    id: str
    kind: str
    min_presentations: int


def load_targets(path: Path = DEFAULT_TARGETS) -> Targets:
    raw = yaml.safe_load(Path(path).read_text(encoding="utf-8"))
    if raw.get("version") != 1:
        raise ValueError(f"{path}: unknown targets version")
    t = raw["targets"]
    return Targets(
        confidence=float(raw["confidence"]),
        match_threshold=float(raw["match_threshold"]),
        first_look_success=float(t["first_look_success"]),
        false_match_rate=float(t["false_match_rate"]),
        median_duration_ms=float(t["median_duration_ms"]),
        max_first_look_gap=float(t["max_first_look_gap"]),
        reference_device=str(raw["reference_device"]),
        min_group_attempts=int(raw["min_group_attempts"]),
        groups={k: tuple(str(v) for v in vs) for k, vs in raw["groups"].items()},
        kit_path=(Path(path).parent / raw["attack_kit"]).resolve(),
    )


def load_kit(targets: Targets) -> tuple[Species, ...]:
    raw = yaml.safe_load(targets.kit_path.read_text(encoding="utf-8"))
    if raw.get("version") != 1:
        raise ValueError(f"{targets.kit_path}: unknown kit version")
    species = tuple(Species(s["id"], s["kind"], int(s["min_presentations"])) for s in raw["species"])
    if len({s.id for s in species}) != len(species):
        raise ValueError("duplicate species in the attack kit")
    return species
