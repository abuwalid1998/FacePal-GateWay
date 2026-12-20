"""Stage Z.1 and Z.2: the daily pilot summary and its proposals.

The summary reads the reports the dashboard shows (gateway-v1 ReportData files) for yesterday
and for the time since the current rollout step began, and writes a Markdown summary. It
proposes the next rollout step or a threshold review, each with its evidence, and never changes
a tenant file or the cohort file: people apply a proposal through a reviewed change.
"""
import hashlib
import json
import subprocess
import sys
from pathlib import Path

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[2]
TOOL = ROOT / "ops/pilot/pilot_summary.py"
sys.path.insert(0, str(TOOL.parent))
import pilot_summary as ps

DAY = "2027-03-10"
SINCE = "2027-03-01"

COLUMNS = {
    "RP-01": ["date", "funding_source", "currency", "payments", "credited", "failed", "in_progress", "success_rate", "credited_value"],
    "RP-03": ["status", "reason_code", "station", "payments", "share_of_all"],
    "RP-05": ["type", "age_band", "open", "past_due", "oldest_raised_at"],
    "RP-09": ["date", "checks", "passed", "step_up", "failed", "blocked", "pass_rate", "step_up_rate", "fail_rate",
              "failed_capture", "failed_geometry", "failed_rppg", "failed_deepfake", "failed_match", "failed_signing"],
    "RP-10": ["date", "fraud_type", "device_model", "attempts"],
    "RP-11": ["device_model", "os_version", "sdk_version", "checks", "failed", "fail_rate", "fraud_attempts"],
    "RP-16": ["month", "currency", "confirmed_payments", "confirmed_value", "saved_payments", "value_saved", "value_lost"],
    "RP-17": ["source", "reason_code", "stepped_up", "held", "declined"],
    "RP-30": ["service", "incidents", "open_now", "minutes_affected", "availability"],
}


def healthy(payments="2000", wrongly_declined="4", value_lost="0.00", availability="1.0000", past_due="0", rppg_declined="3"):
    """Reports for a calm period: 2,000 payments, a handful of genuine customers declined."""
    return {
        "RP-01": [[DAY, "account", "ILS", payments, str(int(payments) - 30), "25", "5", "0.9850", "174250.00"]],
        "RP-03": [["DECLINED", "RISK_DECLINE", "risk", "12", "0.0060"], ["REJECTED", "AM04", "bank", "13", "0.0065"]],
        "RP-05": [["EX-07", "under_1h", "2", past_due, "2027-03-10T09:00:00Z"]],
        "RP-09": [[DAY, "2100", "2010", "60", "30", "0", "0.9571", "0.0286", "0.0143", "4", "2", "14", "1", "8", "1"]],
        "RP-10": [[DAY, "SCREEN_REPLAY", "Pixel 7", "3"]],
        "RP-11": [["Pixel 7", "14", "1.2.0", "900", "9", "0.0100", "3"], ["Galaxy A14", "13", "1.2.0", "300", "15", "0.0500", "0"]],
        "RP-16": [["2027-03", "ILS", "0", "0.00", "3", "1200.00", value_lost]],
        "RP-17": [["face_check", "rppg", "5", "0", rppg_declined],
                  ["alert", "VELOCITY", "2", "1", str(int(wrongly_declined) - int(rppg_declined))]],
        "RP-30": [["connector", "0", "0", "0", availability], ["iburaq", "0", "0", "0", "1.0000"]],
    }


def write_reports(base: Path, day_rows, step_rows, since=SINCE):
    for folder, rows, start in (("day", day_rows, DAY), ("step", step_rows, since)):
        d = base / folder
        d.mkdir(parents=True, exist_ok=True)
        for rid, r in rows.items():
            data = {"report_id": rid, "from": start, "to": DAY, "time_zone": "Asia/Jerusalem",
                    "generated_at": "2027-03-11T05:00:00Z", "columns": COLUMNS[rid], "rows": r}
            (d / f"{rid}.json").write_text(json.dumps(data))


@pytest.fixture
def pilot(tmp_path):
    tenants = tmp_path / "tenants"
    tenants.mkdir()
    tenant = yaml.safe_load((ROOT / "tenants/sbka.yaml").read_text())
    tenant["sdk"]["rollout_percent"] = 1
    (tenants / "sbka.yaml").write_text(yaml.safe_dump(tenant, sort_keys=False))
    cohorts = tmp_path / "cohorts.yaml"
    cohorts.write_text(yaml.safe_dump({"banks": {"sbka": {"step": 1, "since": SINCE}}}))
    return tmp_path, tenants, cohorts


def run(tmp_path, tenants, cohorts, day_rows=None, step_rows=None, since=SINCE, rollout=None, ok=True):
    write_reports(tmp_path / "reports", day_rows or healthy(), step_rows or healthy(), since)
    out = tmp_path / "out"
    extra = []
    if rollout is not None:
        (tmp_path / "rollout.json").write_text(json.dumps(rollout))
        extra = ["--rollout", str(tmp_path / "rollout.json")]
    proc = subprocess.run(
        [sys.executable, str(TOOL), "--bank", "sbka", "--day", DAY, "--reports", str(tmp_path / "reports"),
         "--tenants", str(tenants), "--cohorts", str(cohorts), "--policy", str(ROOT / "ops/pilot/rollout.yaml"),
         "--out", str(out), *extra],
        capture_output=True, text=True, check=False)
    if not ok:
        assert proc.returncode != 0
        return proc.stderr
    assert proc.returncode == 0, proc.stderr
    return (out / f"sbka-{DAY}.md").read_text()


def live(version=4, percent=1, cohorts=("staff",), kill=False):
    """GET /api/integrations/sdk (or gateway-v1 getSdkSettings) once a change was made on the dashboard."""
    return {"min_version": "1.0.0", "rollout_percent": percent, "cohorts": list(cohorts), "kill_switch": kill,
            "version": version, "changed_at": "2027-03-01T07:00:00Z"}


def digest(*paths):
    return [hashlib.sha256(p.read_bytes()).hexdigest() for p in paths]


def test_Z2_the_summary_covers_volumes_declines_face_checks_exceptions_and_integrations(pilot):
    md = run(*pilot)
    for heading in ("## Volumes", "## Declines by reason", "## Face checks", "## Devices", "## Fraud",
                    "## Genuine customers declined", "## Exceptions", "## Integrations", "## Proposals"):
        assert heading in md
    assert "2000 payments" in md and "0.9850" in md
    assert "RISK_DECLINE" in md and "AM04" in md
    assert "rppg 14" in md, "failed face checks by step"
    assert "Galaxy A14" in md, "the device group with the highest failure rate"


def test_Z2_money_stays_a_decimal_string():
    assert ps.money_sum(["0.10", "0.20"]) == "0.30"
    with pytest.raises(ValueError):
        ps.money_sum(["1.5e3"])


def test_Z2_the_summary_never_changes_a_tenant_or_the_cohort_file(pilot):
    tmp_path, tenants, cohorts = pilot
    before = digest(tenants / "sbka.yaml", cohorts)
    run(*pilot)
    assert digest(tenants / "sbka.yaml", cohorts) == before
    assert sorted(p.name for p in (tmp_path / "out").iterdir()) == [f"sbka-{DAY}.md"]


def test_Z1_a_calm_step_past_its_minimum_days_proposes_the_next_one_with_evidence(pilot):
    md = run(*pilot)
    assert "Propose: move sbka from 1% to 10%" in md
    assert "-  rollout_percent: 1" in md and "+  rollout_percent: 10" in md, "the change people would make"
    assert "0.0020" in md, "wrongly declined genuine payments: 4 of 2000"
    assert "Not applied" in md


def test_Z1_a_step_that_has_not_run_its_minimum_days_stays(pilot):
    tmp_path, tenants, cohorts = pilot
    cohorts.write_text(yaml.safe_dump({"banks": {"sbka": {"step": 1, "since": "2027-03-08"}}}))
    md = run(tmp_path, tenants, cohorts, since="2027-03-08")
    assert "Stay at 1%" in md and "3 of 7 days" in md
    assert "Propose: move" not in md


def test_Z1_too_many_genuine_customers_declined_holds_the_rollout(pilot):
    rows = healthy(wrongly_declined="15", rppg_declined="12")
    md = run(*pilot, step_rows=rows)
    assert "Propose: move" not in md
    assert "0.0075" in md and "0.0050" in md, "the measured rate and the limit"


def test_Z1_money_lost_to_fraud_proposes_stepping_back(pilot):
    md = run(*pilot, step_rows=healthy(value_lost="450.00"))
    assert "Propose: step sbka back from 1% to staff" in md
    assert "450.00" in md


def test_Z2_one_face_check_step_behind_most_wrong_declines_proposes_a_threshold_review(pilot):
    md = run(*pilot, step_rows=healthy(wrongly_declined="15", rppg_declined="12"))
    assert "Propose: review face_check.min_rppg" in md
    assert "0.60 to 0.58" in md, "a small step"
    assert "fraud-lead" in md and "pilot bank" in md, "who signs a threshold change"


def test_Z2_a_threshold_review_never_goes_below_the_sdk_floor():
    assert ps.threshold_step("min_rppg", "0.51") == "0.50"
    assert ps.threshold_step("min_rppg", "0.50") is None
    assert ps.threshold_step("max_deepfake", "0.19") == "0.20"
    assert ps.threshold_step("max_deepfake", "0.20") is None


def test_Z1_the_cohort_file_and_the_tenant_file_must_agree(pilot):
    tmp_path, tenants, cohorts = pilot
    cohorts.write_text(yaml.safe_dump({"banks": {"sbka": {"step": 10, "since": SINCE}}}))
    write_reports(tmp_path / "reports", healthy(), healthy())
    proc = subprocess.run(
        [sys.executable, str(TOOL), "--bank", "sbka", "--day", DAY, "--reports", str(tmp_path / "reports"),
         "--tenants", str(tenants), "--cohorts", str(cohorts), "--policy", str(ROOT / "ops/pilot/rollout.yaml"),
         "--out", str(tmp_path / "out")],
        capture_output=True, text=True, check=False)
    assert proc.returncode != 0 and "rollout_percent" in proc.stderr


def test_Z1_the_staff_step_needs_the_staff_cohort_open_in_the_tenant_file(pilot):
    tmp_path, tenants, cohorts = pilot
    tenant = yaml.safe_load((tenants / "sbka.yaml").read_text())
    tenant["sdk"]["rollout_percent"] = 0
    (tenants / "sbka.yaml").write_text(yaml.safe_dump(tenant, sort_keys=False))
    cohorts.write_text(yaml.safe_dump({"banks": {"sbka": {"step": "staff", "since": SINCE}}}))
    write_reports(tmp_path / "reports", healthy(), healthy())
    args = [sys.executable, str(TOOL), "--bank", "sbka", "--day", DAY, "--reports", str(tmp_path / "reports"),
            "--tenants", str(tenants), "--cohorts", str(cohorts), "--policy", str(ROOT / "ops/pilot/rollout.yaml"),
            "--out", str(tmp_path / "out")]
    proc = subprocess.run(args, capture_output=True, text=True, check=False)
    assert proc.returncode != 0 and "sdk.cohorts" in proc.stderr
    tenant["sdk"]["cohorts"] = ["staff"]
    (tenants / "sbka.yaml").write_text(yaml.safe_dump(tenant, sort_keys=False))
    proc = subprocess.run(args, capture_output=True, text=True, check=False)
    assert proc.returncode == 0, proc.stderr
    assert "Stay at staff" in (tmp_path / f"out/sbka-{DAY}.md").read_text(), "10 of the 14 days staff must run"


def test_Z2_a_report_for_the_wrong_period_is_refused(pilot):
    tmp_path = pilot[0]
    write_reports(tmp_path / "reports", healthy(), healthy())
    f = tmp_path / "reports/day/RP-01.json"
    data = json.loads(f.read_text())
    data["from"] = "2027-03-09"
    f.write_text(json.dumps(data))
    with pytest.raises(ps.Refused, match="RP-01"):
        ps.load_reports(tmp_path / "reports/day", DAY, DAY)


def test_Z1_the_rollout_policy_holds_the_ladder_and_the_done_when_limits():
    policy = yaml.safe_load((ROOT / "ops/pilot/rollout.yaml").read_text())
    assert policy["ladder"] == ["staff", 1, 10, 50, 100]
    assert policy["gates"]["max_wrongly_declined_rate"] == "0.0050", "Z: wrongly declined genuine payments under 0.5%"
    assert policy["gates"]["max_value_lost"] == "0.00", "Z: no customer funds lost"


def test_Z1_the_pilot_cohort_file_starts_every_bank_at_staff():
    cohorts = yaml.safe_load((ROOT / "ops/pilot/cohorts.yaml").read_text())
    assert cohorts["banks"] == {} or all(b["step"] in ("staff", 1, 10, 50, 100) for b in cohorts["banks"].values())


def test_IN04_a_rollout_changed_on_the_dashboard_is_checked_instead_of_the_tenant_file(pilot):
    tmp_path, tenants, cohorts = pilot
    tenant = yaml.safe_load((tenants / "sbka.yaml").read_text())
    tenant["sdk"]["rollout_percent"] = 0
    (tenants / "sbka.yaml").write_text(yaml.safe_dump(tenant, sort_keys=False))
    md = run(*pilot, rollout=live(version=4, percent=1))
    assert "Propose: move sbka from 1% to 10%" in md
    assert "On the dashboard (Integrations, Change rollout, from change 4)" in md
    assert "share 1% to 10%" in md, "the change people would make, where they make it"
    assert "tenants/sbka.yaml" not in md, "a dashboard change outranks the file's share (ADR-0060)"
    err = run(*pilot, rollout=live(version=4, percent=10), ok=False)
    assert "rollout_percent 10" in err and "dashboard" in err


def test_IN04_version_0_means_the_tenant_file_still_sets_the_rollout(pilot):
    md = run(*pilot, rollout=live(version=0, percent=1))
    assert "+  rollout_percent: 10" in md, "no dashboard change yet: the file is what people edit"


def test_IN04_facepal_switched_off_on_the_dashboard_proposes_no_step(pilot):
    md = run(*pilot, rollout=live(version=5, kill=True))
    assert "Stay at 1%: FacePal is switched off" in md and "change 5" in md
    assert "Propose: move" not in md
