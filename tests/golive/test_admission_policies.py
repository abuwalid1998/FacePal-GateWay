"""Every admission policy is deployed, and the models' zone is under all of them (ADR-0091)."""

import re
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
SECURITY = ROOT / "platform/security"
POLICIES = SECURITY / "kyverno/policies"


def test_B1_every_policy_in_the_folder_reaches_the_cluster():
    listed = yaml.safe_load((SECURITY / "manifests/kyverno/kustomization.yaml").read_text())["resources"]
    deployed = {Path(r).name for r in listed if "/policies/" in r}
    assert deployed == {f.name for f in POLICIES.glob("*.yaml")}


def test_B1_the_models_zone_is_under_every_policy_that_goes_by_zone():
    for f in POLICIES.glob("*.yaml"):
        text = f.read_text()
        zones = [e["values"] for r in yaml.safe_load(text)["spec"]["rules"] for m in r["match"]["any"]
                 for e in (m["resources"].get("namespaceSelector") or m["resources"].get("selector") or {}).get("matchExpressions", [])]
        assert not zones or any("ml" in z for z in zones), f.name


def test_B1_vaults_agent_is_facepals_build_of_the_version_the_chart_expects():
    image = yaml.safe_load((SECURITY / "apps/values/vault.yaml").read_text())["injector"]["agentImage"]
    version, digest = image["tag"].split("@")
    assert re.fullmatch(r"sha256:[0-9a-f]{64}", digest) and image["repository"].endswith("/facepal/vault-agent")
    dockerfile = (ROOT / "platform/images/vault-agent/Dockerfile").read_text()
    assert re.search(rf"^FROM hashicorp/vault:{re.escape(version)}@sha256:[0-9a-f]{{64}}$", dockerfile, re.M)


def test_B1_every_production_image_has_a_place_in_the_registry():
    found = [f.parent.relative_to(ROOT) for top in ("services", "platform/images", "ml/risk")
             for f in (ROOT / top).rglob("Dockerfile") if "node_modules" not in f.parts]
    # The names build-sign.yml gives them.
    built = {"risk-model" if str(d) == "ml/risk" else "-".join(d.parts[2 if d.parts[0] == "platform" else 1:]) for d in found}
    listed = (ROOT / "infra/live/production/site-b/registry/terragrunt.hcl").read_text()
    names = re.search(r"repositories = \[(.*?)\]", listed, re.S).group(1)
    assert set(re.findall(r'"([a-z-]+)"', names)) == built
