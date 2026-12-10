import json
import subprocess
import sys
from pathlib import Path

from facepal_eval import gates, report, synthetic
from facepal_eval.targets import load_kit, load_targets

EVAL = Path(__file__).resolve().parent.parent


def test_markdown_has_a_row_for_every_group_even_without_data():
    targets = load_targets()
    data = synthetic.generate(seed=3, impostors=1000, attempts=600, groups_only={"head_covering": "none"})
    text = report.markdown(gates.evaluate(data, targets, load_kit(targets)))
    for value in ("none", "hijab", "cap_or_hat", "other"):
        assert f"| head_covering={value} |" in text
    assert "no data" in text
    assert "SYNTHETIC" in text


def test_cli_writes_both_reports_and_exits_by_verdict(tmp_path):
    trials = tmp_path / "trials.jsonl"
    rows = synthetic.rows(synthetic.generate(seed=5, impostors=2000, attempts=400))
    trials.write_text("\n".join(json.dumps(r) for r in rows) + "\n", encoding="utf-8")
    out = tmp_path / "out"
    run = subprocess.run(
        [sys.executable, "-m", "facepal_eval", "--trials", str(trials), "--out", str(out)],
        cwd=EVAL, capture_output=True, text=True,
    )
    assert run.returncode == 3, run.stderr  # synthetic: not evidence
    summary = json.loads((out / "report.json").read_text())
    assert summary["verdict"] == "NOT_EVIDENCE"
    assert (out / "report.md").read_text().startswith("# FaceReader evaluation")
