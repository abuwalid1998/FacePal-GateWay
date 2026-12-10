# sdk/android (mobile lead and security lead, .github/CODEOWNERS)

The Android SDK (stage P, ADR-0020). Rules live in `core` (plain JVM, fully unit-tested); the
`facepal` library adds the Keystore, Play Integrity, App Links and screens.

- Keys: StrongBox, else TEE, with an attestation challenge. Fail closed: no software keys outside
  `AttestationMode.Sandbox`. Changing `HardwareKeys.kt`, `Attestors.kt`, `SecureStore.kt`,
  `Es256.kt`, `Jws.kt` or `AttestationTokens` is crypto code: flag the pull request for security review.
- The binding strings in `AttestationTokens` must match `PlatformAttestation` in the FPID vault;
  both test against `contracts/examples/attestation-binding.vectors.json`.
- Payloads (challenge, evidence, enrolment) are written in the contracts' field order and tested
  against the schemas in `contracts/`. Money is a decimal string; never a float.
- Never add a field for a face image or template; never accept a card number as an account reference.
- Words go in `sdk/strings/facepal-strings.json` (Arabic and English); run `scripts/sdk-strings.py`.

Commands: `./gradlew ktlintCheck test lintDebug` (needs `ANDROID_HOME`).
