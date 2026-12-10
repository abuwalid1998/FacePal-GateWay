# ADR-0020: Phone SDK, enrolment attestation, device proofs and signed settings

- Status: accepted
- Date: 2026-12-10
- Deciders: mobile lead, security lead, solution architect
- Stage: P (P.1 to P.7)

## Context
Stage P puts FacePal inside the bank's app (design components 01 to 04, customer journey Part A).
The card asks for hardware keys proven by attestation that fail closed, Play Integrity and App
Attest, certificate pinning, remote settings, a fallback to the bank's own confirmation, Arabic
and English, and a sample app per platform. ADR-0015 left two follow-ups for this stage: verify
Play Integrity and App Attest, then refuse sandbox attestations in production. The cell router
still refused every phone call outside sandbox (`RefuseAttestation`, stage G).

Four questions needed an answer on the server before the SDKs could be built against it:
1. What exactly proves, at enrolment, that the device key lives in secure hardware in the bank's genuine app?
2. How does the phone authenticate each later call at the edge?
3. How do settings (kill switch, rollout, thresholds) reach the phone without becoming an attack path?
4. Where do the SDKs' platform-neutral rules live, so they can be tested without a device?

## Options considered
1. Enrolment attestation on Android:
   a. Play Integrity alone. It proves the app and device, but says nothing about where the key is.
   b. Key Attestation alone. It proves the key is in a TEE or StrongBox on a locked, verified device,
      but it cannot prove freshness: the challenge is fixed before the key exists.
   c. Both, bound together. The SDK picks a 32-byte key attestation challenge `c`. The Play
      Integrity nonce is `base64url(SHA-256("facepal-enrol-v1." + keyId + "." + base64url(c)))`.
      Google's fresh, signed verdict then names both the key and its hardware attestation.
2. Play Integrity decoding: (a) Google's `decodeIntegrityToken` API on every enrolment, or (b) local
   decryption with the app's response keys from the Play Console, kept in Vault.
3. Enrolment attestation on iOS. App Attest attests its own key, not ours, so:
   (a) App Attest with `clientDataHash = SHA-256("facepal-enrol-v1." + keyId)`; or
   (b) DeviceCheck only, which proves nothing about the key or the app build.
4. Phone authentication per call:
   (a) A Play Integrity or App Attest assertion on every call. Strongest app signal, but a Google
       round trip, quota, and per-install assertion state at the edge.
   (b) A device proof: a short-lived JWS made with the enrolled, attested device key and bound to
       method and path, which the router checks against the FPID vault.
   (c) mTLS client certificates on phones. That means certificate issuance and rotation on millions
       of devices.
5. Remote settings: (a) plain JSON over pinned TLS, or (b) a JWS signed with FacePal's link key,
   verified against the JWKS the SDK already trusts for payment links.
6. SDK structure:
   (a) Android-only and iOS-only code throughout.
   (b) A platform-neutral core: on Android a pure-Kotlin module, on iOS a Swift target that also
       builds on Linux with swift-crypto. Thin platform layers on top for keys, attestation, links
       and screens.

## Decision
- **Android enrolment: 1c with 2b.** `play_integrity` tokens carry the key attestation chain and
  the integrity token as base64url JSON. The FPID vault checks the following, and refuses on any
  parse failure:
  - the chain ends at one of Google's hardware attestation roots, bundled from
    https://android.googleapis.com/attestation/root;
  - no certificate in the chain is on Google's status list;
  - the leaf holds the enrolled key;
  - the key is EC P-256, sign-only, generated in TEE or StrongBox, according to the hardware list;
  - the bootloader is locked and boot is verified;
  - the package and signing digest are the bank's own;
  - the Play verdict is `PLAY_RECOGNIZED` and `MEETS_DEVICE_INTEGRITY`, at most 10 minutes old,
    and carries the bound nonce.

  The vault records where the attestation proved the key lives (`strongbox` or `tee`), not what
  the phone declared.
- **iOS enrolment: 3a.** `app_attest` tokens carry the App Attest key ID and attestation object.
  Apple's validation steps are followed in full: chain to the App Attestation root, nonce, key ID,
  RP ID hash, counter 0, environment AAGUID and credential ID. The genuine app only creates keys in
  the Secure Enclave, so the vault records `secure_enclave`. The development environment is
  accepted for sandbox banks only.
- **Sandbox attestations** need both a synthetic bank and `fpid-vault.attestation.allow-sandbox`,
  which is off by default and off in the site deployment (closes the ADR-0015 follow-up).
- **Phone calls: 4b.** `X-FacePal-App-Attestation` carries a device proof:
  - header `typ facepal-device+jws` with `kid` set to the key thumbprint;
  - payload `tenant_id`, `htm`, `htu`, `iat` and `jti`, valid two minutes either side of `iat`.

  The router looks the key up at `GET /internal/v1/devices/by-key/{kid}/public` on the FPID vault
  in the bank's cell. That call returns no references, and answers are cached for 10 seconds.
  `ATTESTATION_MODE=device` is the default, and `stub` remains for unit tests only.
- **Settings: 5b.** The new operation `getSdkSettings` is public and returns
  `{"settings_jws": ...}` (`contracts/sdk-settings.schema.json`). It is built from the `sdk` and
  `face_check` blocks of the tenant file and signed with the link key. One signature is reused per
  bank per hour, so a public endpoint cannot drain the HSM. The SDK rejects settings older than the
  copy it holds, and never applies anything weaker than its built-in minimums. Certificate pins are
  never remote settings; they ship inside the SDK.
- **SDK structure: 6b.** The Android core is `sdk/android/core` and the iOS core is the
  `FacePalCore` target of `sdk/ios`. Each holds link checks, challenge building, approval signing,
  settings, the setup flow and the API client. The FaceReader interface is in
  `sdk/facereader-core/api`, with a mock until stage R.

## Consequences
- Banks must register their apps in their tenant file (`apps.android`, `apps.ios`), and must put
  their Play Integrity response keys in Vault (rendered to `/vault/secrets/play-integrity/<tenant>.json`).
  A bank that skips either cannot enrol on that platform; it is refused, never let through.
- Apple's App Attestation root could not be fetched from this build environment (apple.com is not
  on its allowlist). The vault reads it from `APPLE_APP_ATTEST_ROOT_FILE`; without it every
  `app_attest` enrolment is refused with `ATTESTATION_UNSUPPORTED`. The platform team adds the
  root, checked against Apple's published fingerprint, to the trust bundle before iOS goes live.
- The vault needs egress to `android.googleapis.com` for the status list, or a mirror. A list
  more than 24 hours stale makes Android enrolment fail with `ATTESTATION_UNAVAILABLE`.
- A revoked device can still read a request for up to 10 seconds through the router cache. Its
  approval is refused at once, because the trust engine never caches.
- A device proof can be replayed only against the same method and path within its two minutes.
  A replayed read reveals a request the device could already see; a replayed approval is answered
  idempotently and the nonce is accepted once.
- Freshness of app integrity after enrolment rests on the key never leaving secure hardware.
  Periodic re-attestation (an assertion every N days) is a follow-up for stage T hardening.
- Device-farm runs (Firebase Test Lab for Android, a macOS runner and device farm for iOS) cannot
  run in the build container used for this stage: it has no KVM, no Mac and no phone. The
  workflows are written; their first green run is the stage's remaining done-when.

## Addendum: choices made while building the SDKs (stage P, parts 2 and 3)

- **Public API names.** Android: `FacePal.init(context, config)`, `FacePal.enrol`, `FacePal.approve`
  on a singleton. iOS: `FacePal(config)` (Swift's `FacePal.init`), then `enrol` and `approve` on
  the instance. The alternative, a Swift singleton with a static `start`, was rejected: Swift
  reserves `init` for initialisers, and an instance is easier to replace in tests. `FacePal.shared`
  keeps the last instance for Universal Links.
- **Screens.** Android uses framework activities with views built in code, not AppCompat or
  Compose. The alternatives were rejected because they add androidx dependencies to every bank
  app and need a theme the bank must align with. iOS uses SwiftUI hosted in a
  `UIHostingController`. On both, the flow runs on a worker thread and asks the screen through a
  blocking question. A dismissed screen answers "cancel", never "yes".
- **Platform-neutral cores.** The Android rules (`sdk/android/core`) are plain JVM and the iOS rules
  (`FacePalCore`) build on Linux with swift-crypto, so both run in CI without a phone. Values that
  must agree across the servers and both SDKs are shared vectors in `contracts/examples`. These
  cover the attestation binding and, new here, the rollout buckets (`sdk-rollout.vectors.json`).
- **Words.** `sdk/strings/facepal-strings.json` is the single bilingual source.
  `scripts/sdk-strings.py` generates the Android resources, the iOS `Localizable.strings` and the
  Android string-ID table; CI fails on drift. The alternative, per-platform files edited by hand,
  was rejected because the two languages drifted in review.
- **Sandbox keys.** A sandbox configuration (`AttestationMode.Sandbox`, refused for non-sandbox
  environments) allows a software key on emulators and simulators. It reports `software_sandbox`,
  which the vault accepts only from synthetic banks with `allow-sandbox`. Production
  configurations delete a key that is not in StrongBox, the TEE or the Secure Enclave, and stop.
- **Link host associations.** `assetlinks.json` and `apple-app-site-association` are generated from
  each bank's `apps:` block by `scripts/app-links.py` into `platform/edge/link-host/`. Synthetic
  banks go to the sandbox host and real banks to production.
- **Lost approval answers.** The SDK retries the same signed approval up to three times with one
  Idempotency-Key. After that it returns `Pending`, so the bank's app follows the payment instead
  of asking the customer again.
