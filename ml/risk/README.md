# ml/risk: the FacePal risk model (stage S)

The LightGBM baseline behind the risk engine (`services/risk-engine`), plus everything needed to
train it, serve it and roll it out. Decisions are in ADR-0023; the model card is
`ml/models/cards/risk-lgbm-baseline.md`.

| Module | What it does |
|---|---|
| `facepal_risk.features` | The reference implementation of `risk-features/1` (`ml/features/features.yaml`). The risk engine must reproduce `ml/features/golden.jsonl` exactly |
| `facepal_risk.synthetic` | Synthetic payments with labelled account takeovers. No customer data |
| `facepal_risk.train` | Trains with a time split, checks the release gates and exports `model.txt` and `metadata.json` |
| `facepal_risk.server` | The KServe V2 inference server: probability plus SHAP contributions |
| `facepal_risk.fetch` | The pod's download of its model, refused unless it has the SHA-256 in the rollout file (ADR-0091) |
| `facepal_risk.registry` | MLflow registration, the shadow report, and promotion (shadow, canary, complete, rollback) through `platform/risk-models/models.yaml` |

```bash
cd ml/risk
python3 -m pip install -r requirements.txt -r requirements-platform.txt
python3 -m pytest -q
python3 -m facepal_risk train --out /tmp/risk-model
python3 -m facepal_risk serve --model /tmp/risk-model --port 8080
```

## Rollout
1. The Kubeflow pipeline (`ml/pipelines/risk_training.py`) trains the model. A failed gate stops
   the run; otherwise it registers the model in MLflow.
2. `promote shadow --version <n>` makes the model score every payment beside the live one,
   without deciding anything.
3. `shadow-report` reads the engine's decision log and checks:
   - at least 1,000 payments;
   - errors at most 0.1%;
   - p95 latency at most 30 ms;
   - at most 1.5× the live model's share of High and Critical scores.
4. `promote canary --version <n>` opens the pull request that sends 10% of traffic to the new
   model. The fraud lead's approval of that pull request is the one human approval.
5. `promote complete` makes the canary live; `promote rollback` drops it.

The MLflow token comes from `MLFLOW_TRACKING_TOKEN`, which the Vault agent sets at run time.
