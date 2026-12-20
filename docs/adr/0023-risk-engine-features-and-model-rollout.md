# ADR-0023: Risk engine, features and model rollout

- Status: proposed (fraud lead as model risk owner; ML lead)
- Date: 2026-12-10
- Deciders: fraud lead, ML lead, solution architect, security lead
- Stage: S

## Context
Every payment needs a score from 0 to 100 within 100 ms (p95, at 1,000 payments per second per
cell). Each score comes with a band, the model version and its top five reasons (design 4.7;
BRD "Fraud score bands"; docs/stages/S.md). The bands and their default actions are:
- Low (0 to 39): approve.
- Medium (40 to 69): step-up liveness.
- High (70 to 89): hold for an analyst for up to 15 minutes.
- Critical (90 to 100): decline, block the device for 24 hours and alert the bank.

Banks may configure the bands "within FacePal's limits". The stage asks for:
- Feast features, online on Redis and offline on Iceberg;
- a rules engine that runs before the model;
- a LightGBM baseline served by KServe;
- the face fraud codes FF-01 to FF-09;
- shadow and canary rollout, where a model moves from the registry to live with one approval.

No real fraud labels exist yet, and the bank keeps the customer data.

## Options considered
1. Where features are computed:
   - (a) everything through the Feast feature server;
   - (b) realtime counters in the risk engine's own Redis, and only the daily batch features
     through Feast;
   - (c) a stream processor (Flink) writing Feast push sources.
2. Keeping training and serving in step:
   - (a) document the features;
   - (b) one feature file read by every side, a Python reference implementation, and golden
     vectors that Python and Kotlin must both reproduce.
3. How to serve the model:
   - (a) KServe's built-in LightGBM server;
   - (b) a custom KServe predictor speaking the same V2 inference protocol that also returns
     SHAP contributions;
   - (c) evaluating the trees inside the risk engine.
4. Turning a score into reasons:
   - (a) feature importance;
   - (b) each payment's SHAP contributions, converted into score points, merged with the rules'
     points.
5. When the model is down or slow:
   - (a) decline;
   - (b) hold;
   - (c) rules-only score with a Medium floor (step-up);
   - (d) rules only, with no floor.
6. How rules combine with the model:
   - (a) rules replace the model;
   - (b) rules add points, set floors, or decline outright, and the model's score is the base.
7. Bank overrides:
   - (a) free;
   - (b) only stricter than FacePal's defaults, within fixed ranges.
8. Rollout:
   - (a) the risk engine splits traffic itself;
   - (b) KServe `canaryTrafficPercent` for the canary, a second InferenceService for shadow
     scoring off the payment path, and a reviewed rollout file as the single approval.
9. Training data:
   - (a) public fraud datasets;
   - (b) synthetic data shaped after the BRD's fraud patterns, until labelled FacePal data
     exists.

## Decision
- **1(b).** The engine keeps the realtime features in Redis (sorted sets per FPID and device,
  with TTLs) and computes them in a few milliseconds. The daily features (merchant fraud rate and
  age) come from the Feast feature server with a 15 ms budget; a slow or missing answer is
  read as unknown (-1). Every decision is logged with its feature vector to the
  `facepal.risk_decision_log.v1` topic, which lands in the Iceberg table
  `facepal.risk.payment_decisions`, Feast's offline `payment_decisions` view. Training joins it
  to fraud labels point in time ("log and wait"). Flink (1c) can replace the counters later
  without changing the features.
- **2(b).** `ml/features/features.yaml` names the 15 features of `risk-features/1` and their
  order. `facepal_risk.features` is the reference implementation. `ml/features/golden.jsonl`
  holds events and the expected vectors, checked in Python and in Kotlin. The model server and
  the engine refuse a model trained on a different feature set.
- **3(b).** `facepal_risk.server` speaks the V2 protocol (`/v2/models/facepal-risk/infer`) and
  returns `probability` and `contributions`. KServe runs it as a custom predictor, one
  InferenceService per role. 3(c) would avoid a network hop, but every model change would then
  need an engine release, and shadow and canary would need new code.
- **4(b).** Score = round(100 × probability) + rule points, clamped to 0..100 and raised to any
  rule floor. The model's points are its positive SHAP contributions, scaled to add up to its
  score above the base rate. The five largest items, model or rule, become the reasons, written
  as in the BRD ("New device: +22").
- **5(c).** The model has a 40 ms timeout. If it times out or fails, the payment is scored by
  rules only, reports the model version `rules-only`, carries the reason "Risk model
  unavailable", and is at least Medium. That means a step-up, never a silent approval and never
  a flood of holds.
- **6(b).** Rules run first:
  - Limits: the bank's per-payment maximum and daily amount per FPID; breaking one declines
    with `LIMIT_EXCEEDED`.
  - Velocity: payments in 10 minutes; failed checks in an hour, which is FF-08.
  - Bank policy: new device above an amount sets a High floor; night above an amount adds
    points.
  - Watchlisted devices set a Critical floor.

  Each rule's points and floors are in the tenant file.
- **7(b).** A bank may move the Medium, High and Critical boundaries down, never up:
  Medium 30–40, High 55–70, Critical 80–90. The hold time may be 5 to 15 minutes. Its limits
  replace FacePal's defaults only where they are lower. Anything outside these ranges stops
  the service from starting.
- **8(b).** `platform/risk-models/models.yaml` lists live, canary (with its percentage) and
  shadow. `python -m facepal_risk promote` changes it and the MLflow aliases. The order is
  registry, then shadow (needs passing gates), then canary (needs a passing shadow report),
  then live. The canary pull request is the one approval: the fraud lead owns the file in
  CODEOWNERS. Completing the canary or rolling it back needs no further approval. The engine
  scores shadow asynchronously, after answering, and logs both scores for the shadow report.
  *Amended by ADR-0054 (stage W, W4-16):* the canary is a separate InferenceService and the risk
  engine sends it its share, read from the canary's metadata; the models run as RawDeployment
  behind mutual TLS. `models.yaml` stays the one approval.
- **9(b).** The baseline is trained on synthetic data only, marked `NOT_EVIDENCE`, like the
  FaceReader harness. The public datasets (card fraud, PaySim) have none of FacePal's signals:
  device age, face check margins, payee novelty. Several are also licensed for research or
  competition use only.
- **Face fraud codes.** FF-01 to FF-05 come from the phone's checks, FF-06 from attestation,
  and FF-07 from the match score. FF-08 comes from the velocity rule, and FF-09 from the risk
  decision (new device + new payee + high amount). The engine attaches the code to the
  decision and to the face check record.
- **Contracts.** This ADR covers:
  - the new event `risk_decision_log.avsc`;
  - the new internal API `risk-v1.yaml` (`scoreRisk`, `recordFaceCheckFailure`), with an
    Idempotency-Key on every write.

  `risk.scored` is unchanged.

## Consequences
- The engine needs Redis and the Feast feature server in each cell. A Feast outage degrades
  two features; it does not stop payments.
- Synthetic metrics (AUC 0.999 on the baseline) say the pipeline works, not that the model
  catches real fraud. The first labelled FacePal data replaces them, and the fraud lead
  re-sets the gates.
- Probabilities are calibrated to the synthetic fraud rate (about 2.5%). Real rates are far
  lower, so a model trained on real data must be recalibrated before its score bands mean the
  same thing.
- Training can only learn from what the engine logged, so the decision log must never be
  dropped. It holds counts, ratios and scores, never identifiers beyond the payment ID.
- What needs revisiting:
  - the 40 ms model timeout and the Medium floor, after a month of live latency;
  - whether FF-09 should be a model output in its own right.
