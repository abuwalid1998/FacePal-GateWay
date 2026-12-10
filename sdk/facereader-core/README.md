# sdk/facereader-core (red zone: ML lead and security lead)

The face check that runs on the phone (design 4.6, component 03; stage R; ADR-0022).

| Folder | What it holds |
|---|---|
| `api/kotlin`, `api/swift` | The `FaceReader` interface that the Android and iOS SDKs call |
| `mock/kotlin`, `mock/swift` | `MockFaceReader`: scripted outcomes, no camera, no model. Sandbox uses it |
| `core/` | The C++17 core and its C interface, `core/include/facereader/facereader.h` |
| `bindings/` | `NativeFaceReader` for Kotlin (JNI) and Swift, model package checks, and the hardware-sealed template vault |

## What the core does
The platform hands the core camera frames, plus two callback tables:
- `fr_models` runs the learned models (detection, embedding, presentation attack, deepfake) on
  TensorFlow Lite or Core ML. The models come from a verified, signed package.
- `fr_vault` seals the template with a non-exportable hardware key.

The core does the rest:
1. **Quality.** Size, centring, roll and yaw, light, sharpness. Each frame gets a hint for the
   customer.
2. **Alignment.** A five-point similarity transform onto the 112 × 112 reference.
3. **Pulse (rPPG).** The plane-orthogonal-to-skin projection on forehead and cheek colour, then
   a least-squares sinusoid fit at 42 to 180 bpm.
4. **Replay check.** Skin colour that changes in step with the background.
5. **Injection check.**
   - The platform reports a virtual camera.
   - Frame times run backwards or are perfectly regular.
   - Frames repeat.
6. **Matching.** Cosine similarity, calibrated by the package. The template carries the package
   version, so new models mean enrolling again.
7. **The decision.** It uses the bank's thresholds, which can never be looser than the built-in
   floors. Step-up captures 1.5× longer and is stricter.

What comes out is the liveness evidence record, which holds scores and context only. No function
returns a frame, crop, embedding, template or heart rate. The core writes no file and no log, and
wipes its copies when a check ends. A check that cannot run comes back as `FR_UNAVAILABLE`,
never as a pass. Examples: no camera, a virtual camera, no template, or no valid model package.

## Bindings
- **Kotlin** (`bindings/kotlin`, Gradle module `:facereader-native` in `sdk/android`).
  `NativeFaceReader` drives the core through JNI. `ModelPackage` verifies a signed package.
  `SealedTemplateVault` seals with AES-256-GCM; the Android SDK gives it a StrongBox or TEE key
  (`HardwareTemplateKey`).
- **Swift** (`bindings/swift`, target `FaceReaderNative`). The same reader through the core's C
  interface, `ModelPackage` with CryptoKit, and `SecureEnclaveTemplateVault`.
- Packages are signed with `ml/packaging/fr_package.py`.

```bash
make facereader    # harness tests, core tests, and core tests under ASan/UBSan
```

The models themselves are not chosen yet (`ml/models/LICENSES.md`). Until they are, the native
reader returns `MODEL_INVALID` and sandbox keeps the mock.
