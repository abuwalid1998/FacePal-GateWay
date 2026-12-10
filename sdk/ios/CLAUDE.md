# sdk/ios (mobile lead and security lead, .github/CODEOWNERS)

The iOS SDK (stage P, ADR-0020): `FacePalCore` holds every rule and is tested on Linux
(`swift test`); `FacePal` adds the Secure Enclave, App Attest, Keychain, pinning, Universal Links
and SwiftUI screens under `#if os(iOS)`. It cannot be compiled on Linux: when you change it, say so
and let the macOS CI job judge it.

- Keep FacePalCore in step with the Android core (`sdk/android/core`): same codes, same field
  order, same vectors (`contracts/examples/*.vectors.json`). A rule changed on one platform is
  changed on the other in the same pull request.
- `Keys.swift`, `Platform.swift` (pinning, Keychain), `ES256.swift`, `JWS.swift` and
  `AttestationTokens` are crypto code: flag the pull request for security review.
- Never add a field for a face image or template; never accept a card number as an account reference.
- Words go in `sdk/strings/facepal-strings.json`; run `scripts/sdk-strings.py`.

Commands: `swift test --package-path sdk/ios` (Linux or macOS); simulator and devices in `.github/workflows/sdk-ios.yml`.
