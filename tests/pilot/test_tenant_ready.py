"""Stage Z.4: a second bank is onboarded from its tenant file.

`ops/pilot/tenant_ready.py` lists what a bank's tenant file still lacks before production:
live connector and clients, the dashboard's actor keys, the bank's apps, an existing cell, the
rollout starting at staff, and no setting looser than FacePal's defaults.
"""
import copy
import subprocess
import sys
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
TOOL = ROOT / "ops/pilot/tenant_ready.py"
sys.path.insert(0, str(TOOL.parent))
import tenant_ready as tr

SBKA = yaml.safe_load((ROOT / "tenants/sbka.yaml").read_text())


def live(**changes):
    """Sandbox Bank A turned into a bank ready for production."""
    t = copy.deepcopy(SBKA)
    t.update(id="pbank", name="Pilot Bank", synthetic=False, bank_code="PBNK", bic="PBNKPS22")
    t["connector"] = {"url": "https://connector.pbank.facepal.example:8443"}
    t["clients"] = {"mtls_subjects": ["CN=connector.pbank.facepal.example"], "oauth_client_ids": ["pbank-dashboard", "pbank-connector"]}
    t["dashboard"] = {"client_id": "pbank-dashboard", "actor_keys": [{"kid": "dashboard-bff-pbank-1", "x": "public-half"}]}
    t["apps"] = {"android": {"package": "ps.example.pbank", "signing_cert_sha256": ["ab" * 32]}}
    t["sdk"] = {**t["sdk"], "rollout_percent": 0, "cohorts": ["staff"]}
    t.update(changes)
    return t


def test_Z4_a_complete_tenant_file_is_ready():
    assert tr.problems(live(), ROOT) == []


def test_Z4_a_sandbox_tenant_is_not_ready_and_every_reason_is_named():
    found = "\n".join(tr.problems(SBKA, ROOT))
    for reason in ("synthetic", "connector.url", "actor_keys", "apps", "rollout_percent"):
        assert reason in found


def test_Z4_a_new_bank_opens_the_staff_cohort_so_its_staff_can_pay_first():
    t = live()
    t["sdk"]["cohorts"] = []
    assert any("sdk.cohorts" in p for p in tr.problems(t, ROOT))


def test_Z4_the_bank_must_live_in_a_cell_that_exists():
    assert any("cell-09" in p for p in tr.problems(live(cell="cell-09"), ROOT))


def test_Z4_the_dashboard_client_must_be_one_of_the_banks_clients():
    t = live()
    t["dashboard"]["client_id"] = "someone-else"
    assert any("dashboard.client_id" in p for p in tr.problems(t, ROOT))


def test_Z4_a_new_bank_never_starts_looser_than_facepals_defaults():
    t = live()
    t["face_check"] = {**t["face_check"], "min_match": 0.88, "max_deepfake": 0.15}
    t["risk"] = {**t["risk"], "bands": {"medium_from": 45, "high_from": 70, "critical_from": 90}}
    found = "\n".join(tr.problems(t, ROOT))
    assert "face_check.min_match" in found and "face_check.max_deepfake" in found and "risk.bands.medium_from" in found


def test_Z4_a_tenant_file_never_holds_a_secret():
    t = live()
    t["connector"]["client_secret"] = "vault:secret/data/pbank"
    assert any("client_secret" in p for p in tr.problems(t, ROOT))


def test_Z4_the_command_exits_non_zero_and_lists_the_gaps(tmp_path):
    f = tmp_path / "pbank.yaml"
    f.write_text(yaml.safe_dump(live(synthetic=True)))
    proc = subprocess.run([sys.executable, str(TOOL), str(f)], capture_output=True, text=True, check=False)
    assert proc.returncode == 1 and "synthetic" in proc.stdout
    f.write_text(yaml.safe_dump(live()))
    proc = subprocess.run([sys.executable, str(TOOL), str(f)], capture_output=True, text=True, check=False)
    assert proc.returncode == 0, proc.stdout
