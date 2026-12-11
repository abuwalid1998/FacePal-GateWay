# Stage S: Fraud and risk engine with the ML platform

Status: Built, awaiting review

Goal: A score from 0 to 100, with reasons, in under 100 ms for every payment

Depends on: L, H

Build: Feature definitions in Feast (online on Redis, offline on Iceberg); rules engine for limits, velocity and bank policy; LightGBM baseline trained on synthetic and public fraud data, served by KServe; bands Low, Medium, High, Critical with tenant overrides; top five reasons; hold queue for High; face fraud codes FF-01 to FF-09; Kubeflow pipelines and MLflow registry; shadow and canary rollout

Tasks:

- [x] S.1 Feast features (online Redis, offline Iceberg)
- [x] S.2 Rules engine for limits, velocity, bank policy
- [x] S.3 LightGBM baseline on synthetic data, served by KServe
- [x] S.4 Bands, tenant overrides, top five reasons, hold queue
- [x] S.5 FF-01 to FF-09 codes
- [x] S.6 Shadow and canary rollout; k6 latency test

Agent prompt:

```text
Read docs/design/ section 4.7 and docs/stages/S.md. Build services/risk- engine (Kotlin) calling a KServe LightGBM model, with rules evaluated before the model. Write features in ml/features with Feast. Every decision returns score, band, model version and five reasons. Add a k6 test for the latency target.
```

Done when:

- [ ] p95 under 100 ms at 1,000 payments per second per cell in a load test
- [x] every band triggers its action in end-to-end tests
- [x] a new model goes from registry to shadow to live with one approval (in the rollout file and chart; to be shown in a cell)

Human review: ML lead, fraud lead (model risk owner)

What was built and what changed from the plan:

Built in three parts: the ML side (part 1, ADR-0023), the risk engine (part 2) and risk in
the payment path with deployment, load test and end-to-end tests (part 3, ADR-0024).

- S.1 Features (`ml/features`):
  - `features.yaml` names the 15 features of `risk-features/1`, in order. `facepal_risk.features`
    is the reference; `golden.jsonl` holds vectors that Python and Kotlin both reproduce.
  - Realtime features live in the engine's Redis (sorted sets per FPID and device). The daily
    merchant features come from Feast (`feature_repo/`), online on Redis, offline on Iceberg,
    with a 15 ms budget; a slow answer reads as unknown (-1).
  - Every decision is logged with its feature vector (`facepal.risk_decision_log.v1`), the
    offline source for training ("log and wait").
- S.2 Rules (`services/risk-engine`), run before the model:
  - bank limits per payment and per day (`LIMIT_EXCEEDED`);
  - velocity (`VELOCITY_10M`, +20), failed checks (`FAILED_CHECKS_1H`, +25, FF-08), takeover
    (`ACCOUNT_TAKEOVER`, +30, FF-09), night high value (+10);
  - floors: a new device paying 2000.00 or more is at least High; with no model, at least
    Medium (`rules-only`);
  - a blocked device is declined (`DEVICE_BLOCKED`).
  Banks may only make the bands and limits stricter (`tenants/*.yaml`, `risk:` block).
- S.3 Model (`ml/risk`): a LightGBM baseline on synthetic data shaped after the BRD's fraud
  patterns (NOT_EVIDENCE). Test ROC AUC 0.999 and recall 0.98 at 1% false positives, on data
  the generator made, so these say nothing about real fraud. Served by a custom KServe predictor
  on the V2 protocol that also returns SHAP contributions. 26 Python tests.
- S.4 Bands and actions: Low approves, Medium asks for a second look (`STEP_UP_REQUIRED`, same
  request, new nonce), High is held in the transaction engine (`HELD`, released or declined by
  the payer's bank, `HOLD_EXPIRED` after at most 15 minutes), Critical declines and blocks the
  device for 24 hours. At most five reasons, rules and model merged in points. The engine has
  46 tests; the payment request service 25; the transaction engine's suite passes.
- S.5 FF-01 to FF-09: classified in the engine and carried on the decision log and fraud
  alerts; failed face checks reach it from the payment request service, with the device named
  by the trust engine once the signature is proved.
- S.6 Rollout and load:
  - `platform/charts/risk-model`: one InferenceService for live (with a canary and
    `canaryTrafficPercent`) and one for shadow scoring off the payment path. The Argo CD
    ApplicationSet `risk-models` reads `platform/risk-models/models.yaml`, the single reviewed file
    a model moves through (registry, shadow, canary, live): one approval is one merged change.
  - `tests/load/risk-engine.js` (k6) and `tests/load/run-risk.sh` (`make load-risk`).

End to end (`make e2e`, `tests/e2e/risk_test.go`): Low approves, Medium asks for a second look
and is credited after it, High is held and then declined or released by the payer's bank (the
merchant's bank cannot decide), Critical is declined and the device blocked, and a payment over
the bank's limit is declined. The e2e serves a fixed model built at test time, because the
synthetic baseline's night feature moves a payment by up to 56 points (ADR-0024).

Load test (`make load-risk`, k6 v1.8.3, one minute per rate). Everything ran on one 4-CPU,
16 GB build machine: k6, the risk engine (one JVM), PostgreSQL, Redis and one model server
process. scoreRisk latency as k6 saw it, no failed requests at any rate:

| Rate (per second) | p50 | p95 | p99 | Dropped | Gate |
|---|---|---|---|---|---|
| 300 | 5.7 ms | 19.6 ms | 43.2 ms | 0 | p95 passes |
| 450 | 9.1 ms | 176 ms | 335 ms | 79 | fails |
| 600 (40 s) | 811 ms | 2.44 s | 3.28 s | 1,173 | fails |
| 1,000 | 2.59 s | 6.07 s | 9.9 s | 21,622 | fails |

At 300 per second the engine's own histogram read p50 4.6 ms, p95 9.8 ms and p99 14 ms. From
about 450 per second the machine runs out of CPU: the engine takes about 1.8 cores and the
Python model server one (a single process). So the stage gate (1,000 per second per cell, p95
under 100 ms) is **not yet shown**. It is to be run in a cell, with the engine's replicas and
at least two model server replicas (the chart's `minReplicas`), as listed in open items.

Changes from the plan:

- The rules sit in the engine, not in a separate rules service; Flink is not used yet (ADR-0023).
- Medium is a second look on the same request, not a new request (ADR-0024).
- A risk decline is recorded by the transaction engine, so the POS sees it like any decline.

Open items:

- The k6 gate (1,000 payments per second, p95 under 100 ms) has to be run in a cell. On one
  shared 4-CPU machine p95 stays under 100 ms up to 300 per second (table above). If one model
  server replica is still the limit in a cell, run it with several workers.
- The SDKs show generic text for `STEP_UP_REQUIRED`, `RISK_CRITICAL`, `LIMIT_EXCEEDED` and
  `DEVICE_BLOCKED`; starting the second look by themselves is the next SDK release.
- The FPID vault's per-customer limits are not yet checked in the payment path.
- The bank dashboard's hold queue screen uses `hold-decisions` (stage U).
- Zone policies for the `ml` namespace (signed images, default deny) with the security lead.
- Real labels: the model stays in shadow until the fraud lead accepts it on labelled data.
