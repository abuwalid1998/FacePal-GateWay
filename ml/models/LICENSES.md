# FaceReader models: licences (stage R)

Red zone: the ML lead, the security lead and legal sign off every row. A model is used only
after legal has read its licence text and the licence of every dataset it was trained on.
**Models are never trained or tuned on customer data.**

The FaceReader core (`sdk/facereader-core/core`) runs no model itself. The phone runs the models
(TensorFlow Lite on Android, Core ML on iOS) behind the `fr_models` interface, and the core does
the rest: alignment, quality, pulse, replay and injection checks, matching and the decision
(ADR-0022). So each row below can be replaced without touching the core.

| Step | Candidate | Licence (to be confirmed by legal) | Status |
|------|-----------|-------------------------------------|--------|
| Face detection | MediaPipe face detector (BlazeFace, short range) | Apache 2.0, per the MediaPipe model card | Candidate: read the model card and the training data terms |
| Landmarks (5 points used) | MediaPipe face landmarker | Apache 2.0, per the MediaPipe model card | Candidate, as above |
| Embedding | None chosen | | **Open.** Widely used research weights (for example InsightFace's published ArcFace models) are for non-commercial research only and **cannot** be used. Options: license a commercial embedding model, or train one on commercially licensed, consented data. ML lead to propose; legal to approve |
| Presentation attack detection (`pad`) | None chosen | | **Open.** Commercial PAD model or own model trained on the attack kit collection (`ml/attack-kit`) |
| Deepfake detection | None chosen | | **Open**, as for PAD |
| Pulse (rPPG) | Plane-orthogonal-to-skin method (Wang et al., 2017), implemented in the core | Published algorithm; no weights | Built in `core/src/rppg.cpp`; legal to run a patent search before production |
| Replay and injection checks | FacePal heuristics in the core | Own code | Built in `core/src/liveness.cpp` |

## Risk model (stage S)

| Part | What | Licence | Status |
|------|------|---------|--------|
| Model | LightGBM gradient-boosted trees, `facepal-risk` | LightGBM: MIT | Built; trained on synthetic data only (`ml/risk`, card `risk-lgbm-baseline.md`) |
| Feature store | Feast | Apache 2.0 | Definitions in `ml/features/feature_repo` |
| Pipelines | Kubeflow Pipelines SDK (kfp) | Apache 2.0 | `ml/pipelines/risk_training.py` |
| Training data | `facepal_risk.synthetic` | Own code | No public fraud dataset is used: none carries FacePal's signals, and several are for research or competitions only (ADR-0023) |

Until the open rows are settled, the SDK keeps using the mock reader in sandbox and the native
reader refuses to run without a signed model package (`MODEL_INVALID`).
