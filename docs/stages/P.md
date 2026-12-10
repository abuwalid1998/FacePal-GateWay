# Stage P: Phone SDK for Android and iOS

Status: Built, awaiting review

Goal: A bank app can add FacePal with two calls

Depends on: J, K

Build: Android (Kotlin) and iOS (Swift) SDKs: init and approve; setup flow with consent and limits; deep links (App Links, Universal Links); link signature check; hardware key creation with attestation; challenge signing; certificate pinning; Play Integrity and App Attest; remote settings; fallback to the bank's confirmation; Arabic and English; a sample bank app. Uses a mock FaceReader until stage R lands

Tasks:

- [x] P.1 FacePal.init and FacePal.approve (Android, iOS)
- [x] P.2 Setup flow with consent and limits
- [x] P.3 Deep links and link signature check
- [x] P.4 Hardware key creation with attestation, challenge signing
- [x] P.5 Certificate pinning, Play Integrity, App Attest
- [x] P.6 Remote settings, fallback, Arabic and English
- [x] P.7 Sample bank apps with the mock FaceReader

Agent prompt:

```text
Read docs/design/ components 01 to 04, docs/design/customer-journey.md Part A and docs/stages/P.md. Build sdk/android and sdk/ios with the public API FacePal.init and FacePal.approve. Keys must be non-exportable and hardware-backed; fail closed if attestation fails. Use the FaceReader interface in sdk/facereader-core/api with the mock implementation for now. Include a sample bank app for each platform.
```

Done when:

- [ ] The sample app enrols and pays in sandbox on a real Android and a real iPhone
- [ ] keys are proven hardware-backed by attestation
- [ ] UI tests run in CI on a device farm

Human review: Mobile lead, security lead for keys and pinning

What was built and what changed from the plan:

Built in three parts: server side (part 1), FaceReader interface with the Android SDK (part 2), and
the iOS SDK with device-farm CI (part 3). Decisions are in ADR-0020 and its addendum.

- Server side (part 1):
  - Enrolment attestation in the FPID vault (`crypto/`):
    - Android key attestation bound to a locally decrypted Play Integrity verdict;
    - iOS App Attest bound to the key thumbprint;
    - sandbox tokens only for synthetic banks with `allow-sandbox`.
  - Phone device proofs (`X-FacePal-App-Attestation`), checked by the cell router against the vault.
  - `getSdkSettings`: the bank's `sdk` and `face_check` blocks, signed with the link key.
  - `contracts/examples/attestation-binding.vectors.json` is tested by the vault and both SDKs.
- `sdk/facereader-core`: the FaceReader interface in Kotlin and Swift, plus `MockFaceReader`.
  Results hold scores and context only; nothing in the interface can carry an image or a template.
- P.1:
  - Android: `FacePal.init/enrol/approve`.
  - iOS: `FacePal(config)` with `enrol` and `approve`.
  - Results: `Approved`, `Declined(code)`, `Fallback(reason)`, `Pending`, `Cancelled`.
  - The rules live in the platform-neutral cores (`sdk/android/core`, `FacePalCore`), mirrored line
    for line.
- P.2: setup runs consent (wording version recorded), then limits within the bank's caps, then
  device checks, the face scan, the hardware key, and finally enrolment through the bank's back
  end and connector. Nothing is sent until every phone-side check passes. A failed key or a
  refused enrolment erases the new template. Card numbers are refused as account references.
- P.3:
  - Links arrive as App Links (`LinkActivity`, autoVerify) or Universal Links (`handle(userActivity:)`).
  - Every link is verified before any screen:
    - the link host;
    - an ES256 JWS from FacePal's JWKS, with rotation refetch at most once a minute;
    - the same request ID;
    - not expired.
  - The payment request fetched from the API must match the link, or nothing is shown.
  - `scripts/app-links.py` generates the link host's association files.
- P.4:
  - Android: a P-256 sign-only key in StrongBox, else the TEE, with an attestation challenge.
    The KeyInfo security level is checked, and a software key is deleted.
  - iOS: a Secure Enclave key, with only its wrapped handle in the Keychain.
  - The approval is signed only after the link check, the request match, the customer's
    confirmation and a face check above the bank's thresholds. It is the contract's challenge,
    in field order, with the evidence hash.
- P.5:
  - Pinning: SPKI pins are built into the SDK, never remote settings. OkHttp `CertificatePinner`
    on Android; a URLSession delegate on iOS.
  - The published environments refuse to start with fewer than two pins.
  - Play Integrity uses a nonce bound to the key attestation. App Attest uses a clientDataHash
    bound to the key ID.
- P.6:
  - Signed settings can tighten the built-in floors, never loosen them.
  - An older copy cannot replace a newer one, so the kill switch cannot be undone by replaying.
  - The minimum SDK version and a stable rollout bucket are enforced. The bucket uses shared
    vectors.
  - The fallback is the bank's confirmation, or a decline when the bank chose `none`.
  - Words come from one source in Arabic and English (`sdk/strings`) and are generated for both
    platforms. The screens follow the bank's language and right-to-left layout.
- P.7: sample bank apps:
  - `sdk/android/sample-bank-app`, with an instrumented test;
  - `sdk/ios/sample-bank-app` (XcodeGen), with an XCUITest against an in-app fake FacePal.
- Tests that ran in the build container:
  - Android core: 45 JUnit tests, including MockWebServer over TLS with pinning.
  - Swift: FacePalCore 27 and FaceReader 3, on Linux.
  - FPID vault: shared vectors.
  - Android: ktlint, and the sample app with its instrumented test both build.
- CI (`sdk-android.yml`, `sdk-ios.yml`):
  - Unit and Robolectric tests, and Android lint.
  - The Swift core on Linux.
  - Emulator and simulator UI tests on pull requests.
  - Firebase Test Lab on real Android phones (Pixel 8 with StrongBox, Galaxy A54) and real
    iPhones from main, once the Test Lab project and iOS signing are configured
    (`vars.FIREBASE_TEST_LAB_*`, `vars.IOS_DEVELOPMENT_TEAM`, signing secrets).

Not done here, and why:

- Done-when items 1 to 3 (a real Android phone and a real iPhone enrolling and paying, attestation
  on real hardware, device-farm UI tests) need phones, a Mac and the Test Lab project. The build
  container has none of them. The workflows are written; their first green run on real devices
  closes the stage.
- The Android Robolectric tests (`facepal`, 9 tests) compile but were not run here. Maven Central
  answered HTTP 429 for Robolectric's native runtime jar on every try. CI runs them.
- The iOS layer (`FacePal` target, sample app) cannot be compiled without Xcode. It is guarded by
  `#if os(iOS)`, and its first compile is the macOS CI job.
- The certificate pins and Apple's App Attestation root must be filled from the platform team's
  inventory before release (ADR-0020 consequences).
