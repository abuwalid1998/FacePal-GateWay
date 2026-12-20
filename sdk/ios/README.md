# FacePal iOS SDK (stage P)

A Swift package. A bank adds the `FacePal` product to its app:

```swift
// At launch: FacePal.init
let facepal = try FacePal(FacePalConfig(
    tenantId: "sbka",
    environment: try .production(),           // pins are part of the build
    enrolmentForwarder: myBackend,            // the bank's server and connector
    attestation: .appAttest,
    faceReader: MockFaceReader()))            // the real FaceReader arrives in stage R

facepal.enrol(from: viewController, request: EnrolRequest(input: setupInput, suggestedLimits: limits)) { outcome in }
facepal.approve(from: viewController, start: .link(url)) { result in }   // .approved, .declined, .fallback, .pending, .cancelled

// Universal Links (SceneDelegate or .onContinueUserActivity):
facepal.handle(userActivity: activity, from: viewController)
```

## Targets

| Target | What | Where it builds and is tested |
|---|---|---|
| `FacePalCore` | Every rule: link checks, challenge and evidence bytes, JWS, device proofs, signed settings, rollout, setup and approval flows, API client over a `Transport` | Any platform with Swift 5.9+ and swift-crypto; `swift test` on Linux in CI |
| `FacePal` | iOS only: Secure Enclave key, App Attest, Keychain store, SPKI-pinned URLSession, SwiftUI screens in Arabic and English, Universal Links | iOS simulator (macOS runner) and real iPhones (Firebase Test Lab) |
| `sample-bank-app` | A bank app (XcodeGen) that enrols and pays in sandbox with the mock FaceReader, and its UI test | Simulator and real iPhones |
| `../facereader-core` | The FaceReader interface and mock (Swift package `FaceReader`, red zone) | Any platform |

## Rules the code keeps (ADR-0020)

- The key is made in the Secure Enclave and attested with App Attest over
  `clientDataHash = SHA-256("facepal-enrol-v1." + key ID)` (shared vectors in `contracts/examples`).
  No enclave or no App Attest stops setup. Only `.sandbox`, refused outside sandbox environments,
  allows the simulator's software key; the FPID vault refuses it elsewhere too.
- Nothing is shown or signed until the link's signature, the request's match with it, the
  customer's confirmation and a face check above the bank's thresholds have all passed.
- Remote settings tighten the built-in minimums, never loosen them; older settings never replace newer.
- Certificate pins live in `Sources/FacePalCore/Environment.swift` (`Pins`), filled at release.
  Published environments refuse to start with fewer than two pins.
- The store is the Keychain, this device only; no reference, token or signature is logged.

## Cohorts (ADR-0058)

After each sign-in the bank's app calls `try FacePal.shared?.setCohort("staff")` for a customer it
knows is staff, and `setCohort(nil)` on sign-out. A cohort the signed settings list gets FacePal
whatever the rollout percentage; the kill switch and minimum version still apply. The name stays
in memory only; FacePal never learns who is in a cohort. A name that is not lower-case letters,
digits and underscores throws `CohortInvalid`.

## Rollout version (ADR-0062)

The signed settings name the dashboard change they carry (`rollout_version`, 0 for the tenant
file alone). An approval's evidence echoes it as `settings_version`, so the bank can count the
phones that hold a change; enrolment does not send it. Settings from an older server carry none,
and the evidence then leaves the field out.

## Build

```bash
swift test --package-path sdk/facereader-core
```

```bash
swift test --package-path sdk/ios
```

Sample app (macOS, Xcode 15+, XcodeGen):

```bash
cd sdk/ios/sample-bank-app && xcodegen generate && open SampleBankApp.xcodeproj
```

Strings: edit `sdk/strings/facepal-strings.json`, then run `scripts/sdk-strings.py`.
