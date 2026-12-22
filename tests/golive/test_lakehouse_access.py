"""One cell never reads another cell's banks in the lakehouse (ADR-0086)."""
import importlib.util
import json
import re
import shutil
import subprocess
import sys
from pathlib import Path

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[2]
SQL = ROOT / "services/reconciliation/src/main/resources/lakehouse"
MARTS = ROOT / "services/reconciliation/dbt/models/marts"
spec = importlib.util.spec_from_file_location("trino_access", ROOT / "scripts/trino-access.py")
access = importlib.util.module_from_spec(spec)
spec.loader.exec_module(access)
RULES = json.loads(yaml.safe_load(access.OUT.read_text())["data"]["rules.json"])
TENANTS = [yaml.safe_load(p.read_text()) for p in (ROOT / "tenants").glob("*.yaml")]


def grant(user, table):
    """The rule Trino would use: the first whose user, schema and table all match."""
    return next(r for r in RULES["tables"] if re.fullmatch(r.get("user", ".*"), user)
                and re.fullmatch(r.get("schema", ".*"), "reports") and re.fullmatch(r.get("table", ".*"), table))


def test_B1_the_access_rules_are_current():
    assert subprocess.run([sys.executable, ROOT / "scripts/trino-access.py", "--check"]).returncode == 0


@pytest.mark.parametrize("query", sorted(p.name for p in SQL.glob("*.sql")))
def test_B1_every_served_query_reads_a_table_its_cell_may_read_cut_to_its_banks(query):
    sql = re.sub(r"--.*", "", (SQL / query).read_text())
    tables, column = re.findall(r"from reports\.(\w+)", sql), re.search(r"where (\w+) = :bank", sql).group(1)
    assert tables
    for t in TENANTS:
        others = [o["id"] for o in TENANTS if o["cell"] != t["cell"]]
        for table in tables:
            rule = grant(f"reconciliation-{t['cell']}", table)
            assert rule["privileges"] == ["SELECT"]
            assert rule["filter"].startswith(f"{column} IN (") and f"'{t['id']}'" in rule["filter"]
            assert not any(f"'{o}'" in rule["filter"] for o in others)
            assert re.search(rf"\b{column}\b", (MARTS / f"{table}.sql").read_text())


@pytest.mark.parametrize("table", ["rpt_fee_statement", "rpt_merchant_statement", "fct_payment_bills"])
def test_B1_a_cell_reads_no_other_model(table):
    assert grant("reconciliation-cell-01", table)["privileges"] == []


def test_B1_an_unknown_user_or_the_old_shared_one_reads_nothing():
    for user in ("reconciliation", "reconciliation-cell-99", "anyone"):
        assert grant(user, "rpt_revenue_share_statement")["privileges"] == []


@pytest.mark.skipif(not shutil.which("helm"), reason="needs helm")
def test_B1_each_cell_signs_in_as_itself_with_its_own_password():
    out = subprocess.run(["helm", "template", "r", str(ROOT / "platform/charts/facepal-service"), "-f",
                          str(ROOT / "services/reconciliation/deploy/values.yaml"), "--set", "cell=cell-02"],
                         capture_output=True, text=True, check=True).stdout
    pod = next(d for d in yaml.safe_load_all(out) if d and d["kind"] == "Deployment")["spec"]["template"]
    env = [(e["name"], e.get("value")) for e in pod["spec"]["containers"][0]["env"]]
    names = [n for n, _ in env]
    assert dict(env)["RECONCILIATION_LAKEHOUSE_USER"] == "reconciliation-$(FACEPAL_CELL)"
    assert names.index("FACEPAL_CELL") < names.index("RECONCILIATION_LAKEHOUSE_USER"), "Kubernetes expands earlier names only"
    notes = pod["metadata"]["annotations"]
    path = "kv/data/facepal/lakehouse/cells/cell-02"
    assert notes["vault.hashicorp.com/agent-inject-secret-lakehouse"] == path
    assert path in notes["vault.hashicorp.com/agent-inject-template-lakehouse"]


def test_B1_the_reports_build_reaches_only_its_own_clusters_kubernetes_api():
    text = (ROOT / "platform/lakehouse/reports-build.yaml").read_text()
    policy = next(d for d in yaml.safe_load_all(text) if d["kind"] == "NetworkPolicy")
    blocks = [t["ipBlock"]["cidr"] for e in policy["spec"]["egress"] for t in e["to"] if "ipBlock" in t]
    assert blocks == ["192.0.2.0/24"], "a documentation range that matches nothing until the cluster's own is patched in"
    appset = (ROOT / "platform/bootstrap/applicationsets/lakehouse.yaml").read_text()
    assert 'index .metadata.annotations "facepal.io/api-cidr"' in appset
    egress = policy["spec"]["egress"]
    index = next(i for i, e in enumerate(egress) if "ipBlock" in e["to"][0])
    assert f"/spec/egress/{index}/to/0/ipBlock/cidr" in appset
