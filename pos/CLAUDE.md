# pos (mobile lead; the acquirer's terminal team reviews, .github/CODEOWNERS)

The FacePal POS plug-in (stage Q, ADR-0021). Rules live in `core` (plain JVM, fully unit-tested);
`app` adds Android screens, host card emulation and the terminal's Keystore-held client
certificate; `test-terminal` runs the core on the command line.

- The terminal vendor's SDK goes behind `Terminal` (`NfcPresenter`, `CustomerDisplay`,
  `Printer`); never call a vendor SDK from `Sale` or the screens.
- One Idempotency-Key per sale and per refund, kept across retries. Never make a new key on retry.
- Check before presenting: the amount typed, `LinkCheck`, `QrPayloadCheck`. Never present a link
  or QR that fails them; cancel the request instead.
- The QR text is the gateway's `qr_payload`, used as given. Until the PMA "Quick" specification
  is confirmed, only the signed link is accepted (`SignedLinkQr`).
- Slips and logs never carry the customer's number, account or name. Money is a decimal string.
- Words for screens and slips are in `Texts` (English and Arabic); every key has both.

Commands (from `pos/`): `./gradlew ktlintCheck test lintDebug assembleDebug` (needs `ANDROID_HOME`);
`./gradlew -Ppos.jvmOnly=true test :test-terminal:installDist` without the Android SDK.
