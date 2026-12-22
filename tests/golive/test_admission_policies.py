"""Every admission policy is deployed, and the models' zone is under all of them (ADR-0091)."""

from pathlib import Path

import yaml

SECURITY = Path(__file__).resolve().parents[2] / "platform/security"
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
