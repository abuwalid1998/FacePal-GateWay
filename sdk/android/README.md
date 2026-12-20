# FacePal Android SDK (stage P)

A bank adds `:facepal` to its app. Three calls:

```kotlin
// Application.onCreate
FacePal.init(this, FacePalConfig(
    tenantId = "sbka",
    environment = FacePalEnvironment.production(),     // pins are part of the build
    enrolmentForwarder = myBackend,                    // the bank's server and connector
    attestation = AttestationMode.PlayIntegrity(cloudProjectNumber = 1234567890L),
    faceReader = MockFaceReader(),                     // the real FaceReader arrives in stage R
))

FacePal.enrol(activity, EnrolRequest(setupInput, suggestedLimits)) { outcome -> /* Ready, Stopped(code), Cancelled */ }
FacePal.approve(activity, ApprovalStart.Link(url)) { result -> /* Approved, Declined, Fallback, Pending, Cancelled */ }
```

`Fallback` means "show the bank's own confirmation"; `Pending` means the answer was lost and the
app should follow the payment rather than ask again. Codes map to words in Arabic and English
through `Messages` (sdk/strings).

## Modules

| Module | What | Tests |
|---|---|---|
| `core` | Plain JVM: link checks, challenge and evidence bytes, JWS, device proofs, signed settings, rollout, setup and approval flows, pinned API client | JUnit 5, MockWebServer over TLS |
| `facepal` | Android: Keystore keys (StrongBox, else TEE; software refused), key attestation and Play Integrity, Keystore-sealed store, App Links, screens | Robolectric |
| `sample-bank-app` | A bank app that enrols and pays in sandbox with the mock FaceReader | Instrumented: emulator on pull requests, real phones in Firebase Test Lab from main |
| `../facereader-core/api/kotlin`, `mock/kotlin` | The FaceReader interface and its stand-in (red zone) | JUnit 5 |

## Rules the code keeps (ADR-0020)

- The key is generated in StrongBox or the TEE with an attestation challenge. If the Keystore
  reports anything else, the key is deleted and setup stops (`KEY_NOT_IN_HARDWARE`). Only a
  sandbox configuration (`AttestationMode.Sandbox`, refused outside sandbox environments) accepts
  software keys, for emulators; the FPID vault refuses them outside sandbox too.
- The Play Integrity nonce binds the verdict to the key: `AttestationTokens.androidNonce`, checked
  against `contracts/examples/attestation-binding.vectors.json` here and in the vault.
- Nothing is shown or signed until the link's signature, the request's match with it, the
  customer's confirmation and a face check above the bank's thresholds have all passed.
- Remote settings tighten the built-in thresholds and device policy, never loosen them; an older
  settings copy cannot replace a newer one (kill switch).
- Cohorts (ADR-0058): after each sign-in the bank's app calls `FacePal.setCohort("staff")` for a
  customer it knows is staff (or `null` on sign-out). A cohort the signed settings list gets
  FacePal whatever the rollout percentage; the kill switch and minimum version still apply. The
  name stays in memory only and FacePal never learns who is in a cohort.
- Rollout version (ADR-0062): the signed settings name the dashboard change they carry
  (`rollout_version`, 0 for the tenant file alone); an approval's evidence echoes it as
  `settings_version`, so the bank can count the phones that hold a change. Never in enrolment.
- Certificate pins live in `core/src/main/resources/.../pins.properties`, filled at release.
  Published environments refuse to start with fewer than two pins.
- No account reference, token or signature is logged; stored values are sealed with a Keystore
  AES-GCM key and bound to their name.

## Build

Needs JDK 21 and the Android SDK (platform 35, build tools 35): `ANDROID_HOME=... ./gradlew`.

```bash
./gradlew ktlintCheck test lintDebug
```

```bash
./gradlew :sample-bank-app:assembleDebug -Pfacepal.api=https://sandbox.api.example -Psample.bankBackend=https://bank.example
```

```bash
./gradlew :sample-bank-app:connectedDebugAndroidTest
```

Strings: edit `sdk/strings/facepal-strings.json`, then run `scripts/sdk-strings.py`.
