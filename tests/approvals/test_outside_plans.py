"""Stage X.2 to X.4: the plans handed to the penetration testers, the liveness lab and the pilot
bank cover what the repository has, so nothing is left out of scope by accident."""

import re
from pathlib import Path

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[2]
APPROVALS = ROOT / "docs/approvals"


def text(rel):
    return (APPROVALS / rel).read_text(encoding="utf-8")


def go_scenarios(rel):
    src = (ROOT / rel).read_text(encoding="utf-8")
    return re.search(r"var scenarios = \[\]string\{([^}]*)\}", src)[1].replace('"', "").replace(" ", "").split(",")


def test_X2_every_public_hostname_and_contract_is_in_the_penetration_test_scope():
    scope = text("pentest/scope.md")
    routes = (ROOT / "platform/edge/generated/httproutes.yaml").read_text(encoding="utf-8")
    hosts = set(re.findall(r'hostnames: \["([^"]+)"\]', routes))
    assert hosts
    for h in hosts:
        assert f"`{h}`" in scope, f"{h} is served by the edge but not in the scope"
    for spec in sorted((ROOT / "contracts/openapi").glob("*.yaml")):
        assert f"`contracts/openapi/{spec.name}`" in scope, f"{spec.name} is not in the scope"
    for part in ("Rules of engagement", "Out of scope", "Reporting", "Retest"):
        assert f"## {part}" in scope


def test_X2_every_attack_species_is_in_the_liveness_lab_plan_with_its_minimum():
    plan = text("liveness-lab/test-plan.md")
    kit = yaml.safe_load((ROOT / "ml/attack-kit/kit.yaml").read_text(encoding="utf-8"))
    for s in kit["species"]:
        row = next((l for l in plan.splitlines() if l.startswith(f"| `{s['id']}`")), None)
        assert row, f"{s['id']} is not in the lab plan"
        assert f"| {s['min_presentations']} |" in row, f"{s['id']}: the plan's minimum differs from the kit"
    for metric in ("APCER", "BPCER", "ISO/IEC 30107-3"):
        assert metric in plan


@pytest.mark.parametrize("sim", ["sim/iburaq/sim.go", "sim/bank/bank.go"])
def test_X3_every_failure_the_sandbox_simulates_is_a_case_in_the_pilot_banks_test_plan(sim):
    plan = text("iburaq/test-plan.md")
    for s in go_scenarios(sim):
        name = s.rstrip(":")
        assert re.search(rf"^\| [A-Z]+-\d+ \| `{re.escape(name)}", plan, re.M), f"{sim}: {name} has no case"


def test_X3_every_case_has_an_expected_outcome_and_an_empty_bank_result_until_signed():
    rows = [l for l in text("iburaq/test-plan.md").splitlines() if re.match(r"^\| [A-Z]+-\d+ \|", l)]
    assert len(rows) >= 17
    for r in rows:
        cells = [c.strip() for c in r.strip("|").split("|")]
        assert len(cells) == 5 and cells[3], f"no expected outcome: {r}"
        assert cells[4] == "TODO(head-of-payments-operations)", f"a bank result is never pre-filled: {r}"


def test_X4_the_pci_scoping_names_the_decision_and_its_owner():
    pci = text("pci-dss/scope.md")
    assert "Decision: open" in pci and "TODO(founder)" in pci
    assert "`pci`" in pci and "services/token-service" in pci
