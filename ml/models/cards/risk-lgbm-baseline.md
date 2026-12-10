# Model card: facepal-risk, LightGBM baseline

## Summary
- Purpose: the fraud and risk score for each FacePal payment (component 10, stage S, ADR-0023).
- Version: `lgbm-<first 12 hex of the model's SHA-256>`, recorded with the full SHA-256 in
  `metadata.json` and in the MLflow registry.
- Inputs: the 15 features of `risk-features/1` (`ml/features/features.yaml`).
- Output: fraud probability and SHAP contributions per feature. Score = round(100 × probability)
  plus the rules' points (the risk engine).
- Owner: fraud lead (model risk owner) and ML lead.

## Intended use
Ranking payments by fraud risk, to approve, step up, hold or decline them under each bank's
bands. It decides nothing alone: rules run first, and a High score sends the payment to a human.
It must not be used to profile customers, set prices, or decide anything outside a payment.

## Training data
Synthetic only (`facepal_risk.synthetic`, seed 7): 3,000 customers, 400 merchants (5% mules) and
60 days. Genuine customers include phone changes, new customers, big purchases, night payments
and failed checks in poor light. Fraud is account takeover in four forms:
- a new device;
- a sleeper device with a test payment days before;
- the customer's own phone used by a look-alike;
- bursts to mule or ordinary merchants.

About 2.5% of payments are fraud. **No customer data.** The training and test split is by
time.

## Evaluation (synthetic test period, days 45 to 60; NOT_EVIDENCE)
| Metric | Value | Gate |
|---|---|---|
| ROC AUC | 0.999 | ≥ 0.95 |
| Average precision | 0.98 | – |
| Recall at 1% false positive rate | 0.98 | ≥ 0.60 |
| Genuine payments scored Low | 99.9% | – |
| Fraud scored Low (missed) | 7.5% | – |

These numbers show that the pipeline works. They say nothing about real fraud, which will look
different. The first labelled FacePal data replaces them, and the fraud lead sets the gates
again.

## Limits and known failures
- Calibrated to a synthetic fraud rate of about 2.5%. Recalibrate on real rates before the
  bands are trusted.
- Takeovers on the customer's own phone, by a look-alike passing the face check, are the
  hardest case (most of the missed fraud). The face check, not this model, is the main defence.
- Merchant fraud rate needs at least 10 payments in 30 days; newer merchants read as unknown.
- No fairness analysis is possible on synthetic data. The features hold no protected
  attributes. Before go-live, look for proxies (for example the channel or the time of day)
  with the fraud lead and compliance.

## Review
Fraud lead (model risk owner) and ML lead, before the first shadow run; then at every promotion.
