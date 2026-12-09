# Stage S: Fraud and risk engine with the ML platform

Status: Not started

Goal: A score from 0 to 100, with reasons, in under 100 ms for every payment

Depends on: L, H

Build: Feature definitions in Feast (online on Redis, offline on Iceberg); rules engine for limits, velocity and bank policy; LightGBM baseline trained on synthetic and public fraud data, served by KServe; bands Low, Medium, High, Critical with tenant overrides; top five reasons; hold queue for High; face fraud codes FF-01 to FF-09; Kubeflow pipelines and MLflow registry; shadow and canary rollout

Tasks:

- [ ] S.1 Feast features (online Redis, offline Iceberg)
- [ ] S.2 Rules engine for limits, velocity, bank policy
- [ ] S.3 LightGBM baseline on synthetic data, served by KServe
- [ ] S.4 Bands, tenant overrides, top five reasons, hold queue
- [ ] S.5 FF-01 to FF-09 codes
- [ ] S.6 Shadow and canary rollout; k6 latency test

Agent prompt:

```text
Read docs/design/ section 4.7 and docs/stages/S.md. Build services/risk- engine (Kotlin) calling a KServe LightGBM model, with rules evaluated before the model. Write features in ml/features with Feast. Every decision returns score, band, model version and five reasons. Add a k6 test for the latency target.
```

Done when:

- [ ] p95 under 100 ms at 1,000 payments per second per cell in a load test
- [ ] every band triggers its action in end-to-end tests
- [ ] a new model goes from registry to shadow to live with one approval

Human review: ML lead, fraud lead (model risk owner)

What was built and what changed from the plan:

_Filled in when the stage is done._
