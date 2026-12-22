"""Adds to rendered workloads (stdin) the containers Vault's injector (vault-k8s 1.5.0) adds to
their pods, so the admission policies judge what a cluster would run. The image is the one
platform/security/apps/values/vault.yaml names. Usage: with_vault_agent.py NAMESPACE"""

import sys
from pathlib import Path

import yaml

VALUES = Path(__file__).resolve().parents[2] / "apps/values/vault.yaml"
NOTE = "vault.hashicorp.com/"


def agent(name):
    image = yaml.safe_load(VALUES.read_text())["injector"]["agentImage"]
    return {
        "name": name,
        "image": f"{image['repository']}:{image['tag']}",   # as the chart joins them
        "command": ["/bin/sh", "-ec"],
        "resources": {"requests": {"cpu": "250m", "memory": "64Mi"}, "limits": {"cpu": "500m", "memory": "128Mi"}},
        "securityContext": {"runAsUser": 100, "runAsGroup": 1000, "runAsNonRoot": True, "readOnlyRootFilesystem": True,
                            "allowPrivilegeEscalation": False, "capabilities": {"drop": ["ALL"]}},
    }


docs = [d for d in yaml.safe_load_all(sys.stdin) if d]
for d in docs:
    d["metadata"].setdefault("namespace", sys.argv[1])
    pod = d.get("spec", {}).get("template", {})
    notes = pod.get("metadata", {}).get("annotations") or {}
    if notes.get(NOTE + "agent-inject") == "true":
        spec = pod["spec"]
        spec["initContainers"] = [agent("vault-agent-init"), *spec.get("initContainers", [])]
        if notes.get(NOTE + "agent-pre-populate-only") != "true":
            spec["containers"].append(agent("vault-agent"))
yaml.safe_dump_all(docs, sys.stdout)
