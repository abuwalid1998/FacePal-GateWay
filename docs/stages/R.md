# Stage R: FaceReader (own track)

Status: Built, awaiting review

Goal: A face, pulse and deepfake check that runs on the phone in about 1.5 seconds

Depends on: B; plugs into P

Build: C++ core with Kotlin and Swift bindings; face detection and landmarks; embedding and matcher; rPPG pulse model; deepfake, replay and injection detectors; template encryption with a hardware key; evaluation harness with labelled test sets split by age, skin tone and head covering; attack test kit (photos, screens, masks, deepfake videos); signed model packages

Tasks:

- [x] R.1 Evaluation harness in ml/eval with per-group reporting
- [x] R.2 C++17 core implementing sdk/facereader-core/api
- [x] R.3 Detection, landmarks, embedding, matcher
- [x] R.4 rPPG, deepfake, replay and injection detectors
- [x] R.5 Template encryption with a hardware key
- [x] R.6 Attack test kit, signed model packages, model cards

Agent prompt:

```text
Read docs/design/ section 4.6 and docs/stages/R.md. Build sdk/facereader-core in C++17 implementing the interface in sdk/facereader-core/api. Start with licensed pretrained models listed in ml/models/LICENSES.md; never train on customer data. Write the evaluation harness in ml/eval first, then improve models until the targets in the card pass. Report every metric per group.
```

Done when:

- [ ] First-look success at least 97% and false match no higher than 1 in 100,000 on the test set
- [ ] attack kit fully caught
- [ ] median check under 1.5 seconds on the reference mid-range phone
- [x] model cards written (template and the core signal checks; the learned models get theirs when chosen)

Human review: ML lead, security lead, an external liveness lab before stage X

Notes from the plan:

The FaceReader is the highest-risk stage. The agent can build the pipeline, harness and bindings quickly, but model quality, attack resistance and fairness need ML experts and an independent lab.

What was built and what changed from the plan:

Built in three parts: the evaluation harness and attack kit (part 1), the C++17 core (part 2),
and the bindings, sealed template vault and signed model packages (part 3). Decisions are in
ADR-0022. The pipeline is complete; the learned models are not chosen yet, so none of the
"Done when" quality items can be claimed.

- R.1 (`ml/eval`):
  - Trials are JSONL records (dataset, comparison, attempt, attack). Unknown fields, customer
    data and unknown group values are refused.
  - Gates use one-sided 95% bounds: exact `1 - 0.05^(1/n)` with zero errors, Wilson otherwise.
    FMR 1 in 100,000 needs 299,572 error-free impostor comparisons, so a small set reports
    INSUFFICIENT_DATA, never PASS.
  - Every metric is reported per group: age band, skin tone (Monk scale, grouped) and head
    covering, with at least 300 attempts per group and a first-look gap of at most 2 points.
  - Synthetic data is always marked NOT_EVIDENCE. 24 tests.
- R.2 (`sdk/facereader-core/core`): C++17 behind a C interface (`facereader.h`). Models run on
  the platform runtime through the `fr_models` callbacks; templates are sealed through `fr_vault`.
  28 tests under GCC, Clang and ASan+UBSan. About 0.7 ms per 640 × 480 frame on the build host,
  models excluded.
- R.3: five-point similarity alignment to the 112 × 112 reference, quality hints, and a cosine
  matcher calibrated by the package. Detection, landmarks and embedding are model steps.
- R.4: rPPG (plane-orthogonal-to-skin projection, sinusoid fit at 42 to 180 bpm), replay
  (face and background moving together), injection (virtual camera, backward or perfectly
  regular frame times, repeated frames). The deepfake score is a model step.
- R.5: Android seals templates with AES-256-GCM under a StrongBox key (TEE if there is none),
  checked to be in secure hardware (`HardwareTemplateKey`). iOS seals with a Secure Enclave key
  (ECIES, `SecureEnclaveTemplateVault`). The blob never leaves the phone.
- R.6:
  - Attack kit: 8 species, 1,050 presentations (`ml/attack-kit/kit.yaml`), each scored on its own.
  - Signed model packages: `manifest.json` plus an ECDSA P-256 signature, made by
    `ml/packaging/fr_package.py` (7 tests) with a key from Vault at release time. Kotlin and
    Swift refuse a package with a bad signature, a changed or unlisted file, a missing step or a
    missing model card.
  - Licences in `ml/models/LICENSES.md` (the InsightFace weights are non-commercial, so they are
    out); model cards in `ml/models/cards/`.
- Bindings:
  - Kotlin (JNI, `bindings/kotlin`, Gradle module `:facereader-native` in `sdk/android`):
    14 tests run the real core through JNI, including a package signed by the Python tool.
  - Swift (`bindings/swift`, target `FaceReaderNative`): 4 tests run the real core on Linux.
    The CryptoKit and Secure Enclave code builds only on Apple platforms and is tested in the
    macOS CI job.

Open items:

- The ML lead picks the detection, embedding, PAD and deepfake models; then the evaluation runs
  on the consented lab set and the external lab runs the attack kit.
- Package `libfacereader_jni.so` with the Android NDK for each ABI (no NDK on the build host).
- Tune the perfectly-regular-timing flag on real phones; some cameras deliver very even frames.
- Pulse signal strength on darker skin tones must be measured per group before the pulse score
  gets any weight beyond its floor.
- Kotlin holds the template briefly in JVM arrays that the garbage collector may copy; the
  arrays are zeroed after use but copies cannot be ruled out (ADR-0022).
- A patent search on the liveness method, before stage X.
