"""python -m facepal_eval --trials trials.jsonl --out reports/ [--targets targets.yaml]

Exit status: 0 PASS, 1 FAIL, 2 INSUFFICIENT_DATA, 3 NOT_EVIDENCE (synthetic data), 4 bad input.
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from . import gates, report
from .targets import DEFAULT_TARGETS, load_kit, load_targets
from .trials import TrialError, load

EXIT = {"PASS": 0, "FAIL": 1, "INSUFFICIENT_DATA": 2, "NOT_EVIDENCE": 3}


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(prog="facepal_eval", description=__doc__.splitlines()[0])
    p.add_argument("--trials", type=Path, required=True)
    p.add_argument("--out", type=Path, required=True)
    p.add_argument("--targets", type=Path, default=DEFAULT_TARGETS)
    args = p.parse_args(argv)
    targets = load_targets(args.targets)
    try:
        data = load(args.trials, targets)
    except TrialError as e:
        print(f"{args.trials}: {e}", file=sys.stderr)
        return 4
    result = gates.evaluate(data, targets, load_kit(targets))
    args.out.mkdir(parents=True, exist_ok=True)
    (args.out / "report.md").write_text(report.markdown(result), encoding="utf-8")
    (args.out / "report.json").write_text(json.dumps(report.as_json(result), indent=2) + "\n", encoding="utf-8")
    print(f"{result.verdict.value}: {args.out / 'report.md'}")
    return EXIT[result.verdict.value]


if __name__ == "__main__":
    sys.exit(main())
