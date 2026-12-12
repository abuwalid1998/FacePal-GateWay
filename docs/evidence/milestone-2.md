# Milestone 2: a real phone pays at a test POS with a live face check, and the dashboard shows it

The plan's milestone 2 (docs/design/development-plan.md, end of stage V). Every piece of
software it needs is built. The scripted version of the same journey passes on every change:
the sample flow with the test terminal, `make e2e`. What is left needs people, devices and two
decisions, so this is a session to run, not code to write. Record the result at the end of this
file and tick "Milestone 2" in docs/stages/V.md only when every check below passed.

## Before the session (blocking)

1. **Face models chosen and packaged.** The embedding, presentation attack and deepfake models
   are still open in `ml/models/LICENSES.md`: the ML lead proposes, legal approves. Until a
   signed model package exists, `NativeFaceReader` answers `MODEL_INVALID` (by design: never a
   pass), and a live face check cannot happen. Package and sign it as in
   `sdk/facereader-core/README.md` (`ModelPackage`).
2. **The sample bank app runs the real reader for this build.** Today `SampleBankApp` always
   uses `MockFaceReader` (sandbox). Add a build flag that selects `NativeFaceReader` with the
   signed package for a device build. It is a small change in `sdk/android/sample-bank-app`
   (and the iOS sample if an iPhone is used); the reader is red zone, so the ML lead and
   security lead review it.
3. **A sandbox the phone can reach.** A staging cell with the sandbox banks (Sandbox Bank A and
   B), the edge on a public name with TLS, and the certificate pins of that name in the SDK's
   `pins.properties`. The sample app is built against it:
   `./gradlew :sample-bank-app:assembleDebug -Pfacepal.api=<sandbox API> -Psample.bankBackend=<sandbox bank backend>`.
4. **A test POS.** An Android terminal (or a phone acting as one, HCE) with the POS app built
   against the sandbox merchant API (`pos/README.md`). Its client certificate goes in the
   Keystore as `facepal-terminal`, and its subject is registered for the sandbox
   (`POST /internal/v1/sandbox/terminals/{terminalId}/certificates`).
5. **Devices.** An Android phone with StrongBox or a TEE and Play Integrity (a real key in
   hardware: the sandbox's software-key allowance is for emulators only and is not used here).
   Good light, a printed photo and a phone showing a video, for the two refusals below.
6. **People.** Someone to pay (a sandbox customer), the merchant's cashier, and an operator of
   Sandbox Bank B with the OPS role signed in to its dashboard (second factor required).

## The session

| # | Step | Expected |
|---|------|----------|
| 1 | The customer enrols in the sample bank app: link, confirm, face enrolment | Enrolment succeeds; the key is in StrongBox or the TEE (`KEY_NOT_IN_HARDWARE` would stop it) |
| 2 | The cashier starts a sale of 87.50 ILS on the POS | The amount and a QR show; NFC is presented |
| 3 | The customer taps or scans, reads the merchant and amount, and approves with their face | A live face check passes above the bank's thresholds; the phone signs the approval |
| 4 | The POS shows the result and prints (or shows) the slip | CREDITED within the service level (RP-04's 10 seconds) |
| 5 | The operator opens Transactions and the payment's journey | The payment is there with every station; no customer identifier unmasked |
| 6 | The operator watches the live monitor during a second sale | The payment appears as it moves, without a reload |
| 7 | A printed photo is held to the camera | Refused (presentation attack); nothing is signed |
| 8 | A video of the customer on another phone is held to the camera | Refused; nothing is signed |
| 9 | After the next morning's build, the operator runs RP-21 for the day | The day's run is MATCHED, with "Figures as of" that morning |

Record for each step: the time, the payment ID, a screenshot of the dashboard (no customer
data in the picture), and the outcome. Steps 7 and 8 are also logged by the attack kit
(`ml/attack-kit`) for the evaluation harness.

## Result

_Not run yet._ Date, people present, devices (model, OS version, security level), the sandbox
environment, every step's outcome, and any finding with its follow-up.
