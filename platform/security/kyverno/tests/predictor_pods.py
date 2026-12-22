"""Turns rendered InferenceServices (stdin) into the Pods KServe 0.14 makes of them (stdout), so
the admission policies can judge them: RawDeployment copies the predictor's pod spec and the
InferenceService's labels, and adds serving.kserve.io/inferenceservice."""

import sys

import yaml

pods = []
for d in yaml.safe_load_all(sys.stdin):
    if d and d["kind"] == "InferenceService":
        meta, spec = d["metadata"], dict(d["spec"]["predictor"])
        for k in ("minReplicas", "maxReplicas"):
            spec.pop(k)
        labels = {**meta["labels"], "serving.kserve.io/inferenceservice": meta["name"]}
        pods.append({"apiVersion": "v1", "kind": "Pod", "spec": spec,
                     "metadata": {"name": meta["name"], "namespace": meta["namespace"], "labels": labels}})
yaml.safe_dump_all(pods, sys.stdout)
