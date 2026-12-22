"""Vault's certificate, who trusts it, and the platform's two Secrets (ADR-0090)."""

import re
import shutil
import subprocess
from pathlib import Path

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[2]
SECURITY = ROOT / "platform/security"


def docs(path):
    return [d for d in yaml.safe_load_all((SECURITY / "manifests" / path).read_text()) if d]


def named(items, kind, name):
    return next(d for d in items if d["kind"] == kind and d["metadata"]["name"] == name)


def values(app):
    return yaml.safe_load((SECURITY / f"apps/values/{app}.yaml").read_text())


def test_B1_vault_gets_a_certificate_for_every_name_it_is_called_by_without_needing_vault():
    items = docs("cert-manager/vault-tls.yaml")
    leaf = named(items, "Certificate", "vault-tls")
    vault = values("vault")
    assert leaf["spec"]["secretName"] in [v["secret"]["secretName"] for v in vault["server"]["volumes"]]
    assert vault["global"]["tlsDisable"] is False
    issuer = named(items, "ClusterIssuer", leaf["spec"]["issuerRef"]["name"])
    assert set(issuer["spec"]) == {"ca"}
    called = set()
    for f in [*ROOT.glob("services/*/deploy*/values.yaml"), *ROOT.glob("platform/**/*.yaml")]:
        called |= set(re.findall(r"https://(vault[a-z0-9.-]*):8200", f.read_text()))
    assert called and called | {"vault.vault.svc"} <= set(leaf["spec"]["dnsNames"])


def test_B1_only_the_ca_certificate_is_copied_and_the_key_stays():
    ca = named(docs("cert-manager/vault-tls.yaml"), "Certificate", "vault-ca")
    bundle = docs("trust-manager/vault-ca.yaml")[0]
    assert bundle["metadata"]["name"] == "vault-ca"
    assert bundle["spec"]["sources"] == [{"secret": {"name": ca["spec"]["secretName"], "key": "ca.crt"}}]
    assert set(bundle["spec"]["target"]) == {"configMap"}
    assert values("trust-manager")["secretTargets"]["enabled"] is False


def agents(objects):
    """Every pod template or workflow that asks for a Vault agent: (annotations, pod spec)."""
    for o in objects:
        if isinstance(o, dict):
            notes = (o.get("metadata") or o.get("podMetadata") or {}).get("annotations") or {}
            if notes.get("vault.hashicorp.com/agent-inject") == "true":
                yield notes, o.get("spec", o)
            yield from agents(o.values())
        elif isinstance(o, list):
            yield from agents(o)


def render(*args):
    if not shutil.which("helm"):
        pytest.skip("helm is not installed")
    out = subprocess.run(["helm", "template", "ci", *args], cwd=ROOT, capture_output=True, text=True, check=True).stdout
    return [d for d in yaml.safe_load_all(out) if d]


def trusts(notes, spec):
    """The agent sees the CA through the mounts of the container it copies."""
    path, name = notes["vault.hashicorp.com/ca-cert"].rsplit("/", 1)
    assert name == "ca.crt"
    copied = notes["vault.hashicorp.com/agent-copy-volume-mounts"]
    containers = spec.get("containers") or [{"name": "main", **t["container"]} for t in spec["templates"]]
    mounts = next(c["volumeMounts"] for c in containers if c["name"] == copied)
    volume = next(m["name"] for m in mounts if m["mountPath"] == path)
    assert {"name": volume, "configMap": {"name": "vault-ca"}} in spec["volumes"]


def test_B1_every_vault_agent_and_every_service_that_calls_vault_knows_its_ca():
    seen = 0
    for f in sorted([*ROOT.glob("services/*/deploy/values.yaml"), *ROOT.glob("services/*/deploy-pci/values.yaml")]):
        for notes, spec in agents(render("platform/charts/facepal-service", "-f", str(f), "--set", "cell=cell-01")):
            trusts(notes, spec)
            env = {e["name"]: e.get("value") for c in spec["containers"] for e in c.get("env", [])}
            assert env["VAULT_CACERT"] == notes["vault.hashicorp.com/ca-cert"], f
            seen += 1
    chart = "platform/charts/dashboard-bff"
    bff = list(agents(render(chart, "-f", f"{chart}/ci/test-values.yaml")))
    assert len(bff) == 2   # the pods and the migration job
    lake = list(agents(yaml.safe_load_all((ROOT / "platform/lakehouse/reports-build.yaml").read_text())))
    assert len(lake) == 1
    for notes, spec in bff + lake:
        trusts(notes, spec)
    assert seen >= 8


def test_B1_kafka_connects_agent_knows_the_ca():
    connect = next(d for d in render("platform/data/kafka") if d["kind"] == "KafkaConnect")
    pod, main = connect["spec"]["template"]["pod"], connect["spec"]["template"]["connectContainer"]
    notes = pod["metadata"]["annotations"]
    assert notes["vault.hashicorp.com/agent-copy-volume-mounts"] == connect["metadata"]["name"] + "-connect"
    assert notes["vault.hashicorp.com/ca-cert"] == main["volumeMounts"][0]["mountPath"] + "/ca.crt"
    assert pod["volumes"][0]["configMap"]["name"] == "vault-ca"


def test_B1_the_two_platform_secrets_hold_what_alertmanager_and_grafana_read():
    items = docs("external-secrets/observability.yaml")
    text = (ROOT / "platform/observability/apps/values/kube-prometheus-stack.yaml").read_text()
    for name, wanted in {
        "alertmanager-receivers": set(re.findall(r"secrets/alertmanager-receivers/([a-z-]+)", text)),
        "grafana-oauth": {"GF_AUTH_GENERIC_OAUTH_CLIENT_SECRET"},
    }.items():
        spec = named(items, "ExternalSecret", name)["spec"]
        assert spec["target"]["name"] == name and name in text
        assert {d["secretKey"] for d in spec["data"]} == wanted


def test_B1_external_secrets_reads_two_paths_for_one_namespace():
    items = docs("external-secrets/observability.yaml")
    assert {d["metadata"].get("namespace", d["metadata"]["name"]) for d in items} == {"observability"}
    keys = {d["remoteRef"]["key"] for i in items if i["kind"] == "ExternalSecret" for d in i["spec"]["data"]}
    policy = (SECURITY / "vault/policies/platform-secrets.hcl").read_text()
    assert set(re.findall(r'path "kv/data/([^"]+)"', policy)) == keys
    assert set(re.findall(r'capabilities = \[([^\]]*)\]', policy)) == {'"read"'}
    limits = values("external-secrets")
    assert limits["scopedNamespace"] == "observability" and limits["scopedRBAC"] is True
    assert limits["processClusterStore"] is limits["processClusterExternalSecret"] is limits["processPushSecret"] is False
    vault = named(items, "SecretStore", "vault")["spec"]["provider"]["vault"]
    assert vault["caProvider"]["name"] == "vault-ca"
    role = vault["auth"]["kubernetes"]["role"]
    assert f"auth/kubernetes/role/{role} " in (SECURITY / "vault/configure.sh").read_text()
