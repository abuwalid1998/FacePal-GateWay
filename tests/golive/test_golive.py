"""Stage Y part 2: what production needs from the repository before people take over.

Config files reach the pods, production is applied only by a person, pages reach on-call
without a secret in Git, logs are kept as long as the PMA pack says, production Site B has its
settings, and the go-live checklist names an owner for every item.
"""
import os
import re
import shutil
import subprocess
from pathlib import Path

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[2]
GEN = ROOT / "platform/config/generated/config-maps.yaml"
OWNERS = {
    "founder", "solution-architect", "security-lead", "legal-counsel", "platform-lead", "ml-lead",
    "head-of-payments-operations", "product-owner", "finance-lead", "fraud-lead", "pilot-bank",
}
CONFIG_ENV = {
    "FACEPAL_TENANTS_DIR": "/etc/facepal/tenants",
    "TENANTS_DIR": "/etc/facepal/tenants",
    "FEE_PLANS_FILE": "/etc/facepal/fee-plans/fee-plans.yaml",
    "FACEPAL_STATUS_NOTICES_FILE": "/etc/facepal/status/notices.yaml",
}


def values(svc):
    return yaml.safe_load((ROOT / f"services/{svc}/values.yaml").read_text())


def services():
    """Each service's deploy folders: deploy (cells), deploy-edge, deploy-pci."""
    return sorted(str(p.parent.relative_to(ROOT / "services")) for p in ROOT.glob("services/*/deploy*/values.yaml"))


# --- config files reach the pods -------------------------------------------------------------

def test_Y1_the_generated_config_maps_are_current():
    run = subprocess.run(["python3", str(ROOT / "scripts/config-maps.py"), "--check"], capture_output=True, text=True)
    assert run.returncode == 0, run.stdout + run.stderr


def test_Y1_every_tenant_file_and_the_status_notices_are_in_the_config_maps():
    maps = {d["metadata"]["name"]: d for d in yaml.safe_load_all(GEN.read_text())}
    tenants = maps["facepal-tenants"]["data"]
    assert set(tenants) == {p.name for p in (ROOT / "tenants").glob("*.yaml")}
    assert maps["facepal-status"]["data"]["notices.yaml"] == (ROOT / "platform/status/notices.yaml").read_text()
    assert maps["facepal-fee-plans"]["data"]["fee-plans.yaml"] == (ROOT / "platform/billing/fee-plans.yaml").read_text()


@pytest.mark.parametrize("svc", services())
def test_Y1_every_config_path_a_service_reads_is_mounted_from_its_config_map(svc):
    v = values(svc)
    mounts = {m["mountPath"] for m in v.get("configFiles", [])}
    for var, path in CONFIG_ENV.items():
        if var in v.get("env", {}):
            assert v["env"][var] == path, f"{svc}: {var} should be {path}"
            assert str(Path(path) if var.endswith("TENANTS_DIR") else Path(path).parent) in mounts, f"{svc}: {var} is not mounted"


def test_Y1_the_engine_reads_the_status_notices():
    assert values("transaction-engine/deploy")["env"]["FACEPAL_STATUS_NOTICES_FILE"] == CONFIG_ENV["FACEPAL_STATUS_NOTICES_FILE"]


def test_Y1_the_status_notices_file_holds_codes_only():
    doc = yaml.safe_load((ROOT / "platform/status/notices.yaml").read_text()) or {}
    for n in doc.get("notices") or []:
        assert set(n) <= {"id", "state", "since", "until", "banks"}


@pytest.mark.skipif(not shutil.which(os.environ.get("HELM", "helm")), reason="helm not installed")
def test_Y1_the_chart_mounts_config_maps_read_only():
    out = subprocess.run(
        [os.environ.get("HELM", "helm"), "template", "ci", str(ROOT / "platform/charts/facepal-service"),
         "-f", str(ROOT / "services/transaction-engine/deploy/values.yaml"), "--set", "cell=cell-01"],
        capture_output=True, text=True, check=True,
    ).stdout
    dep = next(d for d in yaml.safe_load_all(out) if d and d["kind"] == "Deployment")
    pod = dep["spec"]["template"]["spec"]
    app = next(c for c in pod["containers"] if c["name"] == "app")
    mounts = {m["mountPath"]: m for m in app["volumeMounts"]}
    for path in ("/etc/facepal/tenants", "/etc/facepal/status", "/etc/facepal/fee-plans"):
        assert mounts[path]["readOnly"] is True
    names = {v["name"]: v for v in pod["volumes"]}
    assert names[mounts["/etc/facepal/tenants"]["name"]]["configMap"]["name"] == "facepal-tenants"


# --- production is applied by a person -------------------------------------------------------

def env_sh(*args, env=None):
    return subprocess.run(["bash", str(ROOT / "scripts/env.sh"), *args], capture_output=True, text=True,
                          stdin=subprocess.DEVNULL, env={**os.environ, **(env or {})})


def test_Y2_production_is_never_applied_without_a_person_at_a_terminal():
    run = env_sh("site", "production", "site-b")
    assert run.returncode != 0
    assert "person" in run.stderr


def test_Y5_the_production_smoke_payment_is_not_scripted():
    run = env_sh("smoke", "production", "cell-01")
    assert run.returncode != 0
    assert "docs/golive/smoke-payment.md" in run.stderr


def test_Y2_vault_init_keeps_the_encrypted_recovery_shares_outside_the_repository():
    script = (ROOT / "scripts/env.sh").read_text()
    init = re.search(r"vault operator init.*?(?<!\\)\n", script, re.S).group(0)
    assert "/dev/null" not in init, "the encrypted recovery shares are returned once; never discard them"
    run = env_sh("vault", "sandbox", "site-b", env={"VAULT_RECOVERY_PGP_KEYS": "a,b", "VAULT_INIT_OUT": str(ROOT / "init.json")})
    assert run.returncode != 0 and "outside the repository" in run.stderr


# --- paging, retention, production site -------------------------------------------------------

def stack_values():
    return yaml.safe_load((ROOT / "platform/observability/apps/values/kube-prometheus-stack.yaml").read_text())


def test_Y3_pages_go_to_on_call_and_tickets_to_the_queue_with_secrets_from_files():
    am = stack_values()["alertmanager"]
    cfg = am["config"]
    routes = {r["matchers"][0]: r["receiver"] for r in cfg["route"]["routes"]}
    assert routes['severity="page"'] == "on-call"
    assert routes['severity="ticket"'] == "tickets"
    text = yaml.safe_dump(cfg)
    assert not re.search(r"(routing_key|api_key|service_key|token|password):\s*\S", text.replace("_file:", "")), "a secret inline"
    for r in cfg["receivers"]:
        for kind in ("pagerduty_configs", "webhook_configs"):
            for c in r.get(kind, []):
                assert any(k.endswith("_file") for k in c) or "url_file" in c, f"{r['name']}: secret must come from a file"
    assert am["alertmanagerSpec"]["secrets"], "the receiver secrets are mounted from a Secret rendered from Vault"


def test_Y3_logs_are_kept_90_days_as_the_design_and_the_pma_pack_say():
    loki = yaml.safe_load((ROOT / "platform/observability/apps/values/loki.yaml").read_text())
    text = yaml.safe_dump(loki)
    hours = int(re.search(r"retention_period: (\d+)h", text).group(1))
    assert hours >= 90 * 24


def test_Y1_production_site_b_has_every_stack_sandbox_has():
    sandbox = {p.name for p in (ROOT / "infra/live/sandbox/site-b").iterdir() if p.is_dir()}
    prod = ROOT / "infra/live/production/site-b"
    assert {p.name for p in prod.iterdir() if p.is_dir()} == sandbox
    assert 'env = "production"' in (ROOT / "infra/live/production/env.hcl").read_text()
    k8s = (prod / "k8s/terragrunt.hcl").read_text()
    assert "min = 3" in k8s, "production node groups keep three nodes, one per zone"
    storage = (prod / "storage/terragrunt.hcl").read_text()
    assert "object_lock = true" in storage


def test_Y1_site_a_waits_for_its_hardware_and_says_so():
    readme = (ROOT / "infra/live/production/site-a/README.md").read_text()
    assert "TODO(platform-lead)" in readme


# --- the go-live checklist -------------------------------------------------------------------

def test_Y4_every_go_live_item_is_a_task_with_an_owner():
    text = (ROOT / "docs/golive/checklist.md").read_text()
    items = [l for l in text.splitlines() if re.match(r"^- \[[ x]\] ", l)]
    assert len(items) >= 25
    for l in items:
        m = re.search(r"Owner: ([a-z-]+)", l)
        assert m and m.group(1) in OWNERS, f"no known owner: {l}"
    for doc in ("smoke-payment.md", "game-day.md", "key-ceremony.md"):
        assert f"({doc})" in text
        assert (ROOT / "docs/golive" / doc).is_file()


def test_Y4_nothing_in_the_go_live_documents_claims_a_result_that_people_have_not_produced():
    for p in (ROOT / "docs/golive").glob("*.md"):
        t = p.read_text()
        assert "- [x]" not in t, f"{p.name}: a ticked box must be ticked by its owner, not written ticked"


AMTOOL = os.environ.get("AMTOOL") or shutil.which("amtool")


@pytest.mark.skipif(not AMTOOL, reason="amtool not installed")
def test_Y3_alertmanager_accepts_the_config_and_routes_each_severity(tmp_path):
    cfg = tmp_path / "alertmanager.yaml"
    cfg.write_text(yaml.safe_dump(stack_values()["alertmanager"]["config"]))
    check = subprocess.run([AMTOOL, "check-config", str(cfg)], capture_output=True, text=True)
    assert check.returncode == 0, check.stdout + check.stderr
    for labels, receiver in (
        (["severity=page", "alertname=FacePalConnectorDown"], "on-call"),
        (["severity=ticket", "alertname=FacePalHoldQueueGrowing"], "tickets"),
        (["alertname=Watchdog", "severity=none"], "watchdog"),
        (["alertname=KubePodCrashLooping", "severity=warning"], "tickets"),
    ):
        run = subprocess.run([AMTOOL, "config", "routes", "test", "--config.file", str(cfg), *labels], capture_output=True, text=True)
        assert run.stdout.strip() == receiver, f"{labels}: {run.stdout} {run.stderr}"
