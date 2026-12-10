# FacePal POS plug-in

The till's FacePal key (stage Q, ADR-0021). The cashier types the amount and presses FacePal.
The request is presented three ways:
- as an NFC tag (Tap and look);
- as a QR code (Scan and look);
- as a request to the customer's phone number.

The result screen then says Approved, Declined or Use another method, with a slip. Refunds go
from the same app.

| Module | What it is |
|---|---|
| `core` | Plain JVM: `Sale` (create, present, long-poll, cancel), `Type4Tag` and `Ndef`, `QrEncoder` (ZXing), `Slip`, `RefundDesk`, `MerchantApi` (merchant-v1) |
| `app` | Android app: `TillActivity`, `RefundActivity`, `FacePalTagService` (HCE), `TerminalTls` (mTLS from the Android Keystore), the emulator `AndroidTerminal` |
| `test-terminal` | The core on the command line, for sandbox runs and `make e2e` |

## A vendor's terminal
Implement `example.facepal.pos.Terminal` with a `(Context)` constructor and build with
`-Ppos.vendorTerminal=<class>`. There are three parts:
- `NfcPresenter` shows the NDEF message (or the app's HCE tag);
- `CustomerDisplay` shows the amount and the QR;
- `Printer` prints the slip.

Without a vendor class, the app uses the emulator terminal: HCE for the tag, its own screen
for the QR, and the slip shown on screen.

## Build
```bash
cd pos && ANDROID_HOME=/path/to/sdk ./gradlew ktlintCheck test lintDebug assembleDebug \
  -Ppos.merchantApi=https://sandbox.merchant.api.facepal.example -Ppos.terminalId=term_001_01
```
The terminal's client certificate must be in the Android Keystore under `facepal-terminal`.
The acquirer's terminal management installs it.

## Test terminal (Q.4)
```bash
cd pos && ./gradlew -Ppos.jvmOnly=true :test-terminal:installDist
```
```bash
POS_MERCHANT_API=https://sandbox.merchant.api.facepal.example POS_TERMINAL_ID=term_001_01 \
POS_CLIENT_CERT=terminal.p12 POS_CLIENT_CERT_PASSWORD_FILE=terminal.pw \
  pos/test-terminal/build/install/facepal-test-terminal/bin/facepal-test-terminal sale --amount 87.50
```
The command prints one JSON line per event on stdout:
- `presented`;
- `tapped`: the link read back from the emulated tag with real Type 4 commands;
- `result`;
- `slip`.

The QR is drawn on stderr. Scan it with the sample bank app. `refund --payment pay_… --amount 20.00`
refunds. A sandbox test terminal's certificate subject is registered with
`POST /internal/v1/sandbox/terminals/{terminalId}/certificates` (in-cell, sandbox banks only).
