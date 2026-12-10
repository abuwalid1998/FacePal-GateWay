# ADR-0022: FaceReader core, models, evaluation and model packages

- Status: proposed. Security review is required: this change touches template sealing and model
  signing (CLAUDE.md, "crypto code").
- Date: 2026-12-10
- Deciders: ML lead, security lead, mobile lead
- Stage: R

## Context
Stage R asks for several things (docs/stages/R.md; solution design 4.6; tech stack, component 03):
- a C++ core with Kotlin and Swift bindings;
- face detection, landmarks, embedding and matching;
- rPPG, deepfake, replay and injection checks;
- the template encrypted with a hardware key;
- an evaluation harness that reports by age, skin tone and head covering;
- an attack kit;
- signed model packages.

The tech stack names TensorFlow Lite on Android and Core ML on iOS. The stage prompt allows only
licensed pretrained models and forbids training on customer data.

The interface the SDK already calls (`sdk/facereader-core/api`) carries scores only. Images,
embeddings and templates never leave the reader.

The release targets are:
- first-look success of at least 97%;
- a false match rate no higher than 1 in 100,000;
- every attack in the kit refused;
- a median check under 1.5 s on the reference phone.

No embedding, presentation attack or deepfake model has a licence we can use yet
(ml/models/LICENSES.md).

## Options considered
1. **Where models run.**
   - (a) TensorFlow Lite's C API, linked into the C++ core on both platforms.
   - (b) Each platform's own runtime, behind a C callback table (`fr_models`): TensorFlow Lite
     from Kotlin, Core ML from Swift. The core does everything that is not a learned model.

   (a) gives a single code path but loses Core ML and the Apple Neural Engine on iOS. (b) uses
   each phone's fastest runtime, and keeps model choice open while the open licence rows are
   settled.
2. **How gates are judged.**
   - (a) Point estimates against the targets.
   - (b) One-sided 95% bounds. When there are no errors, the exact binomial bound is used;
     otherwise the Wilson bound.

   With (a), "no false match in 10,000 comparisons" would pass a 1 in 100,000 target.
3. **Groups.**
   - (a) Fine-grained attributes.
   - (b) Coarse bands, recorded with consent in the lab:
     - age band;
     - Monk Skin Tone grouped into three;
     - head covering: none, hijab, cap or hat, other.

   A group needs 300 attempts before its own gate can pass. The gap between the best and worst
   group is capped at 2 points.
4. **Template sealing.**
   - (a) The core encrypts with a key the platform hands it.
   - (b) The platform seals and opens with a non-exportable hardware key, through a `fr_vault`
     callback table: Android Keystore AES-256-GCM (StrongBox, else TEE), or Secure Enclave
     ECIES on iOS. The core never sees key material, and it wipes its plaintext copies.
5. **Model package signatures.**
   - (a) Ed25519.
   - (b) ECDSA P-256 with SHA-256 over a manifest that lists the SHA-256 of every file.

   Ed25519 is not in the Android JCA below API 33, and our minimum is API 28. P-256 is in the JCA
   and in CryptoKit. The signing key lives in Vault or the HSM; the SDK pins the public keys.
6. **Capture length.**
   - (a) 3 s or more, which gives a stronger pulse signal.
   - (b) 1.2 s by default, configurable, to meet the 1.5 s median target. Step-up multiplies the
     capture time by 1.5.
7. **Swift build.**
   - (a) A prebuilt xcframework.
   - (b) A SwiftPM C++ target that compiles the same core sources. This also builds and tests on
     Linux in CI.

## Decision
1. (b). Models run on the platform runtime behind `fr_models`. The core does capture handling,
   alignment, quality, rPPG, replay and injection checks, matching, the decision and timings.
2. (b), as implemented in `ml/eval`.
3. (b). Customer data is refused. Synthetic sets are always NOT_EVIDENCE.
4. (b).
5. (b). The tool is in `ml/packaging`; the verifiers are in the Kotlin and Swift bindings.
6. (b). The pulse score is one signal among several, never a decision on its own. Liveness also
   needs the presentation attack model, the replay check and the deepfake check.
7. (b).

## Consequences
- **What is built.** The pipeline, harness, attack kit, bindings and packaging. A real check still
  needs licensed models: the native reader refuses to run without a verified package and reports
  `MODEL_INVALID`, and sandbox keeps the mock reader.
- **What cannot be claimed yet.** None of the "Done when" items can be met until the ML lead
  picks the models, the lab collects the consented test set, and the external liveness lab runs
  the attack kit.
- **Per-platform model code.** Each platform runs its own model calls, so model I/O code exists
  twice (Kotlin and Swift). The core's contract for it is a single C header.
- **JNI and the garbage collector.** On Android the template passes through JVM byte and float
  arrays. They are zeroed after use, but the garbage collector may have copied them first. The
  sealed blob is safe; the plain template may linger in memory until it is overwritten. The
  check-time window is short and the phone is the customer's own.
- **Native library packaging.** The Android SDK needs `libfacereader_jni.so` for each ABI,
  built with the NDK. The JVM build and tests use a host build of the same sources.
- **What needs revisiting.**
  - The thresholds and pulse calibration, once lab data exists.
  - Capture length, if the pulse score proves too weak at 1.2 s.
  - The open licence rows.
