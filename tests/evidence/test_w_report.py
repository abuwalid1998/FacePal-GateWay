"""Tests for scripts/w-report.py, the stage W evidence report (ADR-0051, W.5).

Run with: python3 -m pytest tests/evidence
"""
import importlib.util
import json
import pathlib
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[2]
_spec = importlib.util.spec_from_file_location("w_report", ROOT / "scripts/w-report.py")
w = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(w)

SVG = "{http://www.w3.org/2000/svg}"


def _run_dir(tmp_path, gateway_p95=196.1, crossed=False, problems=None, credited=10):
    d = tmp_path / "load-local-r20"
    d.mkdir()
    summary = {"metrics": {
        "gateway_work": {"med": 54.5, "p(95)": gateway_p95, "p(99)": 258.8,
                         "thresholds": {"p(95)<300": crossed}},
        "tap_to_approved": {"med": 1049.6, "p(95)": 1495.8, "thresholds": {"med<6000": False}},
        "payments_approved": {"count": 10},
        "payments_not_approved": {"count": 0},
        "dropped_iterations": {"count": 0},
    }}
    (d / "k6-summary.json").write_text(json.dumps(summary))
    (d / "ledger.json").write_text(json.dumps(
        {"payments": 10, "credited": credited, "problems": problems}))
    (d / "run.txt").write_text("rate=20 duration=2m\nworker_parallelism=8 vus_per_rate=15\n")
    (d / "risk-engine-metrics.txt").write_text(
        'facepal_risk_assessment_seconds{quantile="0.95"} 0.020709376\n')
    return d


def test_W5_every_target_and_done_when_item_has_a_row_with_where_it_was_measured():
    report = w.build(ROOT)["docs/evidence/W-report.md"]
    for target in ["Availability", "Risk decision", "Gateway work per payment", "Tap to Approved",
                   "Unknown iBURAQ status resolved", "Throughput", "RPO", "RTO",
                   "Live event display"]:
        rows = [line for line in report.splitlines() if line.startswith(f"| {target} |")]
        assert rows, f"no row for {target}"
        assert len(rows) == 1 and rows[0].count("|") == 7, rows
    for item in ["Service level objectives met at 2,000 payments per second",
                 "Site failover with no lost payment and recovery under 5 minutes",
                 "No open critical or high findings"]:
        assert f"| {item}" in report


def test_W5_a_target_not_yet_measured_in_staging_says_so():
    for row in w.targets(w.Evidence(ROOT)):
        assert row.staging == "Not run yet", row


def test_W5_a_crossed_k6_threshold_is_reported_as_not_met(tmp_path):
    run = w.load_run(_run_dir(tmp_path, gateway_p95=868.6, crossed=True))
    assert run.thresholds_crossed == ["gateway_work p(95)<300"]
    assert w.verdict_below(run.gateway_p95, 300) == "Not met"


def test_W5_a_run_whose_ledger_has_problems_is_not_balanced(tmp_path):
    assert w.load_run(_run_dir(tmp_path)).ledger_balanced
    other = tmp_path / "other"
    other.mkdir()
    assert not w.load_run(_run_dir(other, problems=["lost"])).ledger_balanced


def test_W5_a_run_with_fewer_credits_than_payments_is_not_balanced(tmp_path):
    assert not w.load_run(_run_dir(tmp_path, credited=9)).ledger_balanced


def test_LM01_the_live_display_verdict_needs_events_and_a_sound_clock():
    live = {"events": 100, "p95_ms": 901.1, "clock_behind": 0, "target_ms": 2000}
    assert w.verdict_live(live) == "Met"
    assert w.verdict_live({**live, "p95_ms": 2000.0}) == "Not met"
    assert w.verdict_live({**live, "events": 0}) == "Not measured"
    assert w.verdict_live({**live, "clock_behind": 1}) == "Not measured"


def test_W5_an_open_high_finding_keeps_the_done_when_item_open():
    text = ("| ID | Severity | Status | Finding | Requirements |\n|---|---|---|---|---|\n"
            "| W4-01 | High | Fixed | a | V1 |\n| W4-02 | High | Open | b | V2 |\n"
            "| W4-03 | Low | Open | c | V3 |\n")
    findings = w.parse_findings(text)
    assert [f.id for f in findings] == ["W4-01", "W4-02", "W4-03"]
    assert [f.id for f in w.blocking(findings)] == ["W4-02"]


def test_W5_charts_have_one_axis_text_in_text_inks_and_a_title():
    out = w.build(ROOT)
    charts = {k: v for k, v in out.items() if k.endswith(".svg")}
    assert len(charts) >= 4
    for name, svg in charts.items():
        root = ET.fromstring(svg)
        assert root.find(f"{SVG}title") is not None, name
        for text in root.iter(f"{SVG}text"):
            assert text.get("fill") in w.TEXT_INKS, (name, text.text, text.get("fill"))
        assert sum(1 for g in root.iter(f"{SVG}g") if g.get("class") == "y-axis") == 1, name


def test_W5_the_committed_report_and_charts_are_current():
    stale = [path for path, body in w.build(ROOT).items()
             if not (ROOT / path).exists() or (ROOT / path).read_text() != body]
    assert not stale, f"run `make w-report`: stale {stale}"
