# Stage P: Phone SDK for Android and iOS

Status: Not started

Goal: A bank app can add FacePal with two calls

Depends on: J, K

Build: Android (Kotlin) and iOS (Swift) SDKs: init and approve; setup flow with consent and limits; deep links (App Links, Universal Links); link signature check; hardware key creation with attestation; challenge signing; certificate pinning; Play Integrity and App Attest; remote settings; fallback to the bank's confirmation; Arabic and English; a sample bank app. Uses a mock FaceReader until stage R lands

Tasks:

- [ ] P.1 FacePal.init and FacePal.approve (Android, iOS)
- [ ] P.2 Setup flow with consent and limits
- [ ] P.3 Deep links and link signature check
- [ ] P.4 Hardware key creation with attestation, challenge signing
- [ ] P.5 Certificate pinning, Play Integrity, App Attest
- [ ] P.6 Remote settings, fallback, Arabic and English
- [ ] P.7 Sample bank apps with the mock FaceReader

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

_Filled in when the stage is done._
