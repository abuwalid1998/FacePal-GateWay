"""Stage Y.3: every alert links to a runbook, and every runbook belongs to an alert.

The rules are a PrometheusRule in platform/observability/rules/; runbooks are in
platform/runbooks/, one per alert, written from platform/runbooks/_template.md. When promtool is
on the PATH (PROMTOOL overrides), the rules are also checked and their unit tests run.
"""
import os
import re
import shutil
import subprocess
from pathlib import Path

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[2]
RULES = ROOT / "platform/observability/rules/facepal-alerts.yaml"
RUNBOOKS = ROOT / "platform/runbooks"
URL = "https://github.com/abuwalid1998/FacePal-GateWay/blob/claude/great-ritchie-7fjfbh/platform/runbooks/"
OWNERS = {"platform-lead", "security-lead", "ml-lead", "head-of-payments-operations", "fraud-lead", "finance-lead"}
SEVERITIES = {"page", "ticket"}


def alerts():
    spec = yaml.safe_load(RULES.read_text())["spec"]
    return [r for g in spec["groups"] for r in g["rules"] if "alert" in r]


def runbook_for(rule):
    return RUNBOOKS / rule["annotations"]["runbook_url"].removeprefix(URL)


def sections(path):
    return [l for l in path.read_text().splitlines() if l.startswith("## ")]


ALERTS = alerts()


def test_Y3_there_are_alerts_and_their_names_are_unique():
    names = [a["alert"] for a in ALERTS]
    assert len(names) >= 12
    assert len(names) == len(set(names))


@pytest.mark.parametrize("rule", ALERTS, ids=lambda r: r["alert"])
def test_Y3_every_alert_links_to_its_runbook_with_a_severity_and_an_owner(rule):
    a = rule["annotations"]
    assert a["runbook_url"].startswith(URL), "runbook_url must point into platform/runbooks/"
    assert a.get("summary") and a.get("description")
    assert rule["labels"]["severity"] in SEVERITIES
    assert rule["labels"]["owner"] in OWNERS
    book = runbook_for(rule)
    assert book.is_file(), f"{rule['alert']}: no runbook at {book.relative_to(ROOT)}"


@pytest.mark.parametrize("rule", ALERTS, ids=lambda r: r["alert"])
def test_Y3_every_runbook_follows_the_template_and_matches_its_alert(rule):
    book = runbook_for(rule)
    text = book.read_text()
    assert text.splitlines()[0] == f"# Runbook: {rule['alert']}"
    assert sections(book) == sections(RUNBOOKS / "_template.md"), f"{book.name}: sections differ from the template"
    assert f"| Severity | {rule['labels']['severity']} |" in text
    assert f"| Owner | {rule['labels']['owner']} |" in text
    assert "TODO" not in text or re.search(r"TODO\([a-z-]+\)", text), "a TODO names its owner role"
    for link in re.findall(r"\]\(([^)#]+)(?:#[^)]*)?\)", text):
        if not link.startswith("http"):
            assert (book.parent / link).resolve().exists(), f"{book.name}: broken link {link}"


def test_Y3_every_runbook_belongs_to_an_alert():
    linked = {runbook_for(r).name for r in ALERTS}
    books = {p.name for p in RUNBOOKS.glob("*.md")} - {"_template.md", "README.md"}
    assert books == linked, f"runbooks with no alert: {sorted(books - linked)}"


def test_Y3_the_runbook_index_lists_every_runbook():
    index = (RUNBOOKS / "README.md").read_text()
    for r in ALERTS:
        assert f"[{r['alert']}]({runbook_for(r).name})" in index


def test_Y3_runbooks_never_ask_for_secrets_or_customer_data_in_the_open():
    for p in RUNBOOKS.glob("*.md"):
        t = p.read_text().lower()
        for bad in ("paste the token", "print the token", "vault read", "kubectl get secret", "account number"):
            assert bad not in t, f"{p.name}: {bad}"


def test_Y3_the_local_prometheus_loads_the_same_rules():
    run = subprocess.run(["python3", str(ROOT / "scripts/local-rules.py"), "--check"], capture_output=True, text=True)
    assert run.returncode == 0, run.stdout + run.stderr
    local = ROOT / "platform/local"
    config = yaml.safe_load((local / "prometheus/prometheus.yml").read_text())
    mounts = yaml.safe_load((local / "docker-compose.yml").read_text())["services"]["prometheus"]["volumes"]
    for path in config["rule_files"]:
        assert any(m.split(":")[1] == path and (local / m.split(":")[0]).exists() for m in mounts), path


PROMTOOL = os.environ.get("PROMTOOL") or shutil.which("promtool")


@pytest.mark.skipif(not PROMTOOL, reason="promtool not installed")
def test_Y3_the_rules_pass_promtool_and_their_unit_tests(tmp_path):
    spec = yaml.safe_load(RULES.read_text())["spec"]
    (tmp_path / "facepal-alerts.rules.yaml").write_text(yaml.safe_dump(spec))
    check = subprocess.run([PROMTOOL, "check", "rules", str(tmp_path / "facepal-alerts.rules.yaml")], capture_output=True, text=True)
    assert check.returncode == 0, check.stdout + check.stderr
    config = (ROOT / "platform/local/prometheus/prometheus.yml").read_text()
    (tmp_path / "prometheus.yml").write_text(config.replace("/etc/prometheus/", f"{ROOT}/platform/local/prometheus/"))
    local = subprocess.run([PROMTOOL, "check", "config", str(tmp_path / "prometheus.yml")], capture_output=True, text=True)
    assert local.returncode == 0, local.stdout + local.stderr
    tests = ROOT / "platform/observability/rules/tests/facepal-alerts-test.yaml"
    shutil.copy(tests, tmp_path / tests.name)
    run = subprocess.run([PROMTOOL, "test", "rules", tests.name], cwd=tmp_path, capture_output=True, text=True)
    assert run.returncode == 0, run.stdout + run.stderr
