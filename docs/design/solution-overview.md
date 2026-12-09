# FacePal: Pay With a Look

_Author: Amjad Khaliliah, Founder of FacePal and Solution Architect · ​Dec 8, 2026_

> Converted from the original PDF for agents and reviewers. Figures are not reproduced; their captions are kept. Tables are kept as fixed-width blocks.

### At a glance

FacePal lets a customer pay by looking at their phone. They tap "Pay with FacePal", the bank app checks their face and their pulse in about a second, and the bank sends the money over iBURAQ, Palestine's instant payment system. The merchant's account is credited within seconds, and the payment is fully settled and reconciled within one business day when every check passes, instead of the 7 to 10 days merchants wait today.

Customers fund payments from their bank account first, and from Visa, Mastercard and licensed wallets through network tokens.

Three decisions shape the design. The face never leaves the phone: the phone sends a signed approval, not a picture. The FacePal Digital ID carries references to payment credentials, never the card numbers themselves. And FacePal builds on the PMA's own digital financial identity, iDplus, so banks extend a system they already run.

FacePal runs on top of the bank's instant payments platform, which this document describes in full in the section "The payment platform underneath".

## The friction wall FacePal removes

Palestine has modern payment rails but still pays in cash. A 2026 expert report for the national e-payments campaign found that 94% of daily transactions are in cash, only 19% to 22% of adults regularly pay digitally, and about 85% of small businesses do not accept electronic payments (MAS, 2026). Focus groups in Hebron and Ramallah named fear of fraud and errors as the reason.

Online shopping runs almost entirely on cash on delivery. In the PCBS 2023 ICT household survey sample, 579 of the 595 respondents who bought online had paid cash on delivery (unweighted case counts, PCBS). Merchants carry the cost: parcels return when nobody is home, and the money passes through the courier before it reaches them.

Access to accounts is growing but still low. Account ownership among adults rose from about 19% in 2011 to about 40% in 2024 (Figure 1), which leaves most adults outside the banking system and makes card-only payment methods a poor fit.

_Figure 1. Adults with an account in Palestine, 2011 to 2024 (World Bank Global Findex_

series).

Global options do not fill the gap either. PayPal does not serve Palestinians with addresses in the West Bank or Gaza (Vice), so a local, bank-based method has to carry the load.

The rails to fix this now exist. The PMA launched iBURAQ on 23 July 2024 for instant transfers between banks and e-wallets (IFN), and by the end of 2024 it had processed 250,000 transfers worth almost $65 million (Central Banking). What is missing is a checkout that customers trust and find easier than cash. That is the gap FacePal fills.

## The FacePal Digital ID: one key ring for every way to pay

The FacePal Digital ID is a signed, encrypted record that points to each of the customer's payment methods without containing any of them. If someone copies it, they get a list of references that only FacePal and the issuing banks can resolve, and that only the customer's own phone can unlock.

This document shortens it to FPID. The PMA already uses "FDID" for its national Digital Financial Identity programme, launched to the public as iDplus in September 2025 (PMA). FacePal's ID sits on top of iDplus instead of competing with it, so a distinct name avoids confusion with regulators.

```text
Part of the FPID     What it holds                       How it is protected
FPID number          A random 128-bit identifier with    Meaningless on its own
                     no personal data
Identity link        A reference to the customer's       Verified once at enrolment
                     verified iDplus identity            through the bank
Bank account         The customer's iBURAQ alias or      Resolved only by the customer's
                     account reference                   bank
Visa and             Network token references issued     Tokens are bound to FacePal and
Mastercard           through the card schemes, never     the device; the card number stays
                     the 16-digit card number            with the issuer
Wallets              References to e-wallets licensed    Each wallet keeps its own
                     by the PMA, and PayPal where        credentials
                     PayPal serves the customer's
                     country
Device binding       The public half of a key created    The private half can never leave
                     inside the phone's secure           the chip
                     hardware
Face template        An identifier for the protected     The template itself is never
reference            face template stored on the         uploaded
                     phone
Part of the FPID      What it holds                     How it is protected
Consent and limits    Per-payment and daily limits,     Changed only after a fresh face
                      allowed merchant types, expiry    check
                      date
Signatures            Signatures from FacePal and the   Any change breaks the signature
                      customer's bank
```

FacePal stores the record encrypted with AES-256-GCM under keys held in a hardware security module, and signs it with ECDSA. The phone keeps only the FPID number and its hardware key.

When the customer pays in a shop, the app can show the FPID as a QR code. That code is a one-time payment pass, signed by the phone's key and valid for 60 seconds, so a photo of it is worthless a minute later.

Using tokens instead of card numbers also helps the bank's numbers. Visa reports that across 8,600 issuers and 800,000 merchants, its network tokens cut fraud rates by 28% and raised approval rates by 3% (Visa).

## The face reader: from a glance to a signed payment

The face reader is a small SDK inside the bank's own app. In about one second it answers two questions, "is this the account owner?" and "is a living person in front of the camera right now?", and only when both answers are yes does it unlock the key that signs the payment. Everything in Figure 2 runs on the phone.

_Figure 2. The face reader pipeline, from camera to signed payment._

The reader works in six steps:

1. Trusted capture. The SDK checks that the app and phone are genuine (Play Integrity on Android, App Attest on iOS) and that frames come from the real camera, not a virtual one. This blocks injection attacks, where a fake video is fed straight into the app.

2. Face geometry. A neural network finds the face and measures it: the distances and angles between landmarks such as eyes, nose and jaw, plus depth where the phone has a 3D sensor. These measurements become a face embedding, a list of numbers that describes the face but cannot be turned back into a photo.

3. Pulse check (rPPG). Each heartbeat changes the colour of the skin very slightly. Remote photoplethysmography reads that change from ordinary camera frames (survey), and a photo, screen or mask has no pulse. Research shows the rPPG signal can flag a 3D mask attack in about one second (arXiv).

4. Deepfake and replay check. A second model looks for the marks that generated or replayed video leaves behind. rPPG is one input here, never the only one, because researchers have shown that pulse signals can themselves be faked (Notre Dame).

5. Match. The new embedding is compared with the enrolled template stored, protected, on the phone.

6. Key release. Only after steps 1 to 5 pass does the phone's secure hardware (Secure Enclave or Android StrongBox) release a private key created at enrolment. The key signs a one-time challenge for this exact payment: amount, merchant and time.

The key is bound to the face and the pulse rather than calculated from them. Face measurements change a little with light, angle and age, and a heartbeat pattern changes from minute to minute, so neither gives the same bits twice. Turning a noisy biometric directly into a stable key (a fuzzy extractor) remains a research problem: a 2026 paper notes that no construction yet offers both strong security and high accuracy, which is why real deployments rely on trusted hardware (IACR). FacePal follows that approach: face geometry and rPPG act as the lock, and the key stays in the chip.

The result is a signed approval that is useless anywhere else. It names one payment, expires in seconds, and was made by a key that never left one specific phone.

## The payment platform underneath

FacePal sits on a bank-grade instant payments platform built in eight layers, from customer channels down to clearing and settlement with iBURAQ and the central bank. A payment travels down the money path (thick blue in Figure P1): channel, edge security,

identity and risk checks, the payment core, then the ledger and the national switch. After the core commits, events flow to notifications, reconciliation, reporting and monitoring (dashed cyan).

_Figure P1. Layered architecture of the instant payments platform._

```text
Layer                  Main components                    Job
1. Channels            Mobile app, web, merchant QR,      Where customers start a
                       SoftPOS, partner APIs              payment
2. Edge and            CDN and WAF, API gateway           Block attacks, authenticate
security                                                  clients, rate-limit
3. Identity and risk   Identity and auth, fraud and AML   Decide in under 100 ms whether a
                       engine, limits                     payment may proceed
Layer                 Main components                     Job
4. Payment core       Payment orchestrator, alias         Run each payment once, safely,
                      directory, confirmation of payee,   end to end
                      request-to-pay, QR, fees
5. Ledger and         Double-entry ledger, core           Hold balances with zero data loss
accounts              banking adapter
6. Clearing and       ISO 20022 gateway, iBURAQ,          Move money between banks
settlement            Buraq RTGS
7. Event backbone     Kafka, partitioned by account       Carry events in order to every
                                                          consumer
8. Post-processing    Notifications, reconciliation,      Receipts, daily reconciliation,
                      lakehouse, observability            reporting, monitoring
```

Seven rules keep it safe and scalable. Only the payment orchestrator writes to the ledger. Services hold no state, so any instance can be replaced or multiplied. Every request carries an idempotency key, so a double tap never charges twice. The outbox pattern keeps the ledger and the event stream in step. Accounts are split into independent cells, so capacity grows by adding cells and a fault stays inside one. Friction follows risk. And ISO 20022 is used end to end.

_Figure P2. Two active regions, each split into cells._

```text
Target                       Value
Availability                 99.99%, 24/7
Inline fraud scoring         Under 100 ms
Throughput at launch         2,000 payments per second, growing per added
                             cell
Data loss on failure (RPO)   0
Target                      Value
Recovery time (RTO)         Under 5 minutes
```

The same platform carries the AI described later in this document. Three layers extend it for AI agents: channels where agents start payments, an agentic gateway that verifies each agent and enforces limits the customer signed, and a platform of specialist operations agents for fraud, repairs, reconciliation, disputes, liquidity, AML and support (Figure P3). AI can propose and start a payment, but the orchestrator still runs every check and moves every unit of money.

_Figure P3. The platform with agentic AI layers._

## Architecture: FacePal on the bank's platform

FacePal adds one SDK to the bank's app and one cloud service beside the bank's payment core. The bank keeps owning the customer, the account and the money; FacePal owns the face check, the FPID and the merchant checkout. Money only moves through the bank's existing orchestrator and iBURAQ (Figure 3).

_Figure 3. FacePal on the instant payments platform._

```text
Part                         Owned by                   Job
Face reader SDK              FacePal, inside the bank   Capture, liveness, match and
                             app                        signing on the phone
Part                          Owned by                     Job
Checkout button and           FacePal                      "Pay with FacePal" on websites,
merchant API                                               apps and QR stands
FPID vault                    FacePal                      Encrypted FPID records, keys in
                                                           an HSM
Trust engine                  FacePal                      Verifies device signatures,
                                                           liveness evidence and scores
                                                           risk
Token connectors              FacePal with the card        Network tokens for Visa and
                              schemes and wallets          Mastercard, wallet references
Bank connector                Installed at the bank        Receives approved payment
                                                           requests and passes them to
                                                           the bank's orchestrator
Payment orchestrator,         Bank                         Same components as the
ledger, fraud engine                                       instant payments platform; they
                                                           still make the final decision
iBURAQ and iDplus             PMA                          Instant settlement and national
                                                           digital identity
```

This split keeps the bank in control and limits FacePal's regulatory load: FacePal never holds customer funds, and the bank can switch the service off with one setting.

## One look, one day: the payment journey

A FacePal payment asks the customer for two actions. The money reaches the merchant's account within seconds, and the payment is final, reconciled and billed within one business day when all conditions hold. Figure 4 follows an online order from the checkout button to the merchant's confirmation.

_Figure 4. A FacePal payment from tap to settlement._

At checkout the merchant's page asks FacePal for a payment request. The customer's bank app opens with the amount and merchant name already filled in. The customer looks at the phone, the face reader signs the request, and FacePal's trust engine checks the signature and the liveness evidence. The bank then runs its usual checks, debits the account and sends the payment over iBURAQ. The merchant receives an instant confirmation, and the customer gets a push receipt.

In a shop the order is reversed: the customer opens the app, looks at the phone, and shows the 60-second FacePal QR code to the merchant's terminal.

If anything fails, the customer falls back to the bank app's normal confirmation, so a failed face check never blocks a payment outright.

### How money moves from A to B

The timings below come from the PMA's iBURAQ regulation, Instructions No. 1 of 2024 (text). They assume all conditions hold: the customer has the balance, the payment is within limits, the risk check passes, the merchant's account is valid and both banks are connected.

```text
When                 What happens                         Basis
Second 0             The customer approves with a look    FacePal
When                 What happens                          Basis
Within 10 seconds    The customer's account is debited     Members must credit within 10
                     and the merchant's account            seconds (Art. 4(12))
                     credited; both are notified
Same moment          The two banks settle with each        Settled instantly, 24x7x365 (Arts.
                     other inside iBURAQ, from             17(1), 18(4))
                     accounts they prefund, 24 hours a
                     day
During Buraq         Banks top up or withdraw their        Arts. 18(7), 19
RTGS hours           iBURAQ balances through the
                     central bank's liquidity windows
00:00 the next       iBURAQ issues the reconciliation      Art. 18(8)
day                  file; banks, FacePal and the
                     merchant reconcile, and FacePal
                     bills its fee
Within 1 business    The payment is final in every         FacePal service target
day                  party's books
Up to 3 days         A payer's bank can request a recall   Art. 11
                     of a mistaken payment, which
                     needs the merchant's approval
```

Payments funded by Visa or Mastercard tokens follow the card scheme's settlement through the merchant's acquirer, so they are not credited in 10 seconds. iBURAQ also caps each payment and each day's total: at launch the cap for individuals was 1,000 shekels per payment and 4,000 per day (Instructions No. 7 of 2024), since amended, so FacePal limits follow whatever caps the PMA currently sets.

## Where the AI works

FacePal uses AI in three places: on the phone to recognise a living customer, in the cloud to score each payment, and in operations to investigate what the models flag. Each model makes one narrow decision, and every money decision still passes the bank's own rules.

```text
Model                    Runs on          Decides                           Target time
Face detection and       Phone            Where the face is and how it is   Under 100
landmarks                                 shaped                            ms
Face embedding and       Phone            Whether this is the enrolled      Under 200
matcher                                   customer                          ms
rPPG pulse model         Phone            Whether blood is flowing under    About 1 s of
                                          the skin                          video
Deepfake and injection   Phone and        Whether the video is real, live   Under 300
detector                 cloud            and from the real camera          ms
Payment risk model       FacePal cloud    A suspicion score from device,    Under 100
                                          location, amount, merchant and    ms
                                          history
Merchant risk model      FacePal cloud    Which merchants show refund,      Daily
                                          chargeback or laundering
                                          patterns
Investigation agents     FacePal          Gather evidence on flagged        Minutes
                         operations       payments and draft cases for
                                          analysts
```

The cloud models learn from confirmed fraud and disputes across every bank on the network, so a scam pattern caught at one bank protects customers at all of them. The phone models are updated through signed SDK releases.

The threat these models face is growing quickly. Entrust's 2026 Identity Fraud Report found that deepfakes are now behind one in five biometric fraud attempts, and that injection attacks rose 40% in a year (Digital Watch). That is why FacePal combines camera integrity, pulse, deepfake detection and payment risk, rather than trusting any single check.

The AI never moves money by itself. A model can approve, ask for a second factor or decline; the bank's orchestrator executes, and analysts approve every account closure or report to the regulator.

## Why it feels effortless

FacePal removes the typing. A card payment online asks for about six actions, a manual bank transfer about seven, and FacePal two (Figure 5). The counts are the author's walk- through of each checkout, not measured user tests.

_Figure 5. Customer actions needed to pay online, by method._

```text
Method            What the customer does
Card online       Type the card number, expiry, security code and name, wait for the SMS
                  code, type it, confirm
Manual bank       Open the bank app, enter the alias, amount and reference, confirm, type
transfer          the code, send proof to the merchant
Cash on           Stay home for the courier, have exact cash ready, hand it over, keep the
delivery          receipt
FacePal           Tap "Pay with FacePal", look at the phone
```

Three more details keep friction low. Enrolment happens once, inside the bank app the customer already uses, reusing the iDplus identity check. Nothing new has to be remembered: no password, PIN or card number. And the merchant gets instant confirmation, so the order ships the same day and nobody waits at home with cash.

## Why it is safe

An attacker has to defeat five independent layers at once: the genuine phone, the living face, the hardware key, the payment risk score and the bank's own controls (Figure 6). Breaking one layer is not enough to move money.

_Figure 6. Five layers between an attacker and the customer's money._

```text
Attack                                      What stops it
Printed photo or phone screen held up to    No pulse in the rPPG signal; texture and
the camera                                  depth checks
Silicone or 3D mask                         rPPG pulse check and depth on phones with
                                            3D sensors
Deepfake video injected through a virtual   App and device attestation, camera integrity
camera                                      check, deepfake detector
Stolen phone                                The thief's face does not match; the key
                                            never unlocks
Stolen FPID or QR code                      It holds references only; the QR expires in 60
                                            seconds and is signed by one phone
Attack                                         What stops it
Breach of FacePal's servers                    No face images, templates or card numbers
                                               stored; FPID records encrypted with HSM
                                               keys
Customer tricked into paying a scammer         Confirmation of the payee's name, payment
                                               risk model, limits for new payees
Replay of an old approval                      Each signature covers one amount, one
                                               merchant and a timestamp, and is accepted
                                               once
```

Privacy is designed in. The customer enrols with explicit consent, sees which banks and merchants their FPID is linked to, and can delete it from the app; deletion wipes the template on the phone and revokes every token. The design follows ISO/IEC 24745 for biometric template protection and ISO/IEC 30107 for presentation attack detection, and FacePal should seek independent liveness testing before launch.

## Plug and Play: FacePal in any bank

A bank adds FacePal with one SDK in its app and one connector beside its payment core; nothing in the core banking system changes. Merchants add a single script tag. Figure 7 shows the four steps from sandbox to live.

_Figure 7. Plug and Play: four steps from sandbox to live._

Every script below is built to be safe by default. Downloads are signature-checked before install, keys come from the bank's HSM and never from files, each payment request is verified and accepted once, and merchants never see account or card data. The domain facepal.example is a placeholder for FacePal's production domain.

Script 1: install the bank connector (bank operations team).

```bash
#!/usr/bin/env bash
set -euo pipefail
VERSION="1.0.0"
BASE="https://downloads.facepal.example/connector/${VERSION}"
# Download the connector and refuse to continue if its signature is wrong
curl -fsSLO "${BASE}/facepal-connector.tar.gz"
curl -fsSLO "${BASE}/facepal-connector.tar.gz.sig"
cosign verify-blob --key facepal-release.pub \
  --signature facepal-connector.tar.gz.sig facepal-connector.tar.gz
# Install in sandbox mode; signing keys stay in the bank's HSM
tar -xzf facepal-connector.tar.gz
./facepal-connector install \
    --bank-id "BANK-PS-001" \
    --hsm-slot 3 \
    --orchestrator-url "https://payments.internal.bank/api" \
    --mode sandbox
```

Script 2: add the face reader to the bank app (Android shown; iOS is the same through Swift Package Manager).

```kotlin
// build.gradle.kts
dependencies {
    implementation("example.facepal:reader-sdk:1.0.0")
}
// Application.onCreate
FacePal.init(
     context = this,
     bankId = "BANK-PS-001",
     environment = FacePal.Env.SANDBOX
)
// When a FacePal payment request reaches the app
FacePal.approve(activity, requestId) { result ->
     when (result) {
         is FacePalResult.Approved -> bankApi.submit(result.signedApproval)
         is FacePalResult.Fallback -> showStandardConfirmation(requestId)
     }
}
```

Script 3: verify each FacePal request at the bank before money moves (Python).

```python
import jwt     # PyJWT
jwks = jwt.PyJWKClient("https://api.facepal.example/.well-known/jwks.json")

def handle_facepal_request(token: str):
    key = jwks.get_signing_key_from_jwt(token).key
    claims = jwt.decode(token, key, algorithms=["ES256"], audience="BANK-PS-001")
    # Each approval is valid once; a replay is rejected
    if replay_store.seen(claims["jti"]):
        raise PermissionError("Replayed FacePal approval")
    # The bank's own orchestrator still runs limits, fraud checks and the ledger
    return orchestrator.create_payment(
        idempotency_key=claims["jti"],
        debtor_ref=claims["fpid_bank_ref"],
        creditor_iban=claims["merchant_iban"],
        amount=claims["amount"],
        currency=claims["currency"],
    )
```

For merchants: add the checkout button (any website).

```html
<script src="https://cdn.facepal.example/v1/checkout.js"
            integrity="sha384-PUBLISHED_HASH"
            crossorigin="anonymous"></script>
<div id="facepal-button"></div>
<script>
  FacePal.button("#facepal-button", {
        merchantId: "M-12345",
        orderId: "ORD-2026-0001",
        amount: "120.00",
        currency: "ILS",
        // Ship only after your server confirms the signed webhook
    onComplete: (r) => { window.location = "/order/" + r.orderId; }
  });
</script>
```

The integrity hash stops a tampered script from loading. Merchants ship goods only after their server receives FacePal's signed payment webhook, never on the browser callback alone.

## Business model and the road ahead

Merchants pay FacePal 0.75% to 1.0% of each payment, and banks earn a share of that fee for every payment their customers make. Customers pay nothing.

```text
Revenue stream                Who pays                 What they get
Transaction fee, 0.75% to     Merchants                Funds in seconds and final within 1
1.0%                                                   business day, no cash on delivery,
                                                       fraud screening included
Integration and custom APIs   Large merchants and      Direct integration, bulk payouts,
                              platforms                B2B flows
Premium analytics and AI      Merchants and banks      Customer insights, advanced fraud
fraud services                                         and dispute tools
Revenue share                 Paid to partner banks    A reason for banks to promote
                                                       FacePal to their customers
```

The fee has to earn its place. iBURAQ transfers currently carry no charge at some banks (Arab Islamic Bank), so merchants will compare FacePal with a free transfer. The case rests on what a plain transfer does not give them: a one-tap checkout, the end of failed cash-on-delivery parcels, and fraud screening.

The road ahead has three stages:

1. Local launch. Solve the 7 to 10 day settlement problem for Palestinian online merchants with two or three partner banks.

2. Ecosystem. Add analytics, fraud APIs and business-to-business payments, and onboard the remaining banks and licensed wallets.

3. Region. Take the biometric trust model to neighbouring MENA markets with instant payment systems, such as Jordan.

### Risks and open questions

```text
Risk                          Why it matters                Response
Customers do not change       Amazon One closed its palm    Start where the pain is
habits                        payments in June 2026         sharpest: online orders that
                              citing limited customer       today rely on cash on delivery
                              adoption
Risk                           Why it matters                  Response
Deepfake and injection         Attackers target the            Layered checks, independent
attacks keep improving         weakest check                   liveness testing, rapid model
                                                               updates
The fee looks high next to     Merchants may stay with         Price against the cost of
free iBURAQ transfers          manual transfers                failed deliveries and fraud;
                                                               pilot results as proof
PayPal is not available to     One promised funding            Lead with bank accounts and
Palestinians                   source is missing for local     local wallets; add PayPal for
                               users                           diaspora customers
Overlap with the PMA's         Regulators may see a            Build on iDplus and present
iDplus                         competing identity scheme       FacePal as its payment layer
Biometric privacy concerns     Low trust is the core           Face data stays on the phone,
                               problem FacePal solves          clear consent, one-tap
                                                               deletion
```

Open questions:

Will the PMA allow a third party to use iDplus identity checks for payment approval, and under which licence? Which two or three banks will join the first pilot? What proportion of target customers have phones with front 3D sensors, and how strong is liveness on the rest? Which liveness test lab will certify the face reader?

## Appendix A. FacePal on trial: how the idea was validated

Verdict: promising, but it needs more validation before a full build. The problem is real, painful and already costing merchants money, and the national rails FacePal needs now exist. What is missing is proof that merchants will pay the fee and that customers will switch from cash. The next step is a manual pilot, not more code.

The test follows the minimalist validation method: name the customer and their pain precisely, solve it by hand first, and treat a payment as the only real proof.

### A.1 Who hurts, and how badly

The first customer is a Palestinian online merchant selling through social media or a small web shop who relies on cash on delivery. They lose money when nobody is home for a parcel, wait for the courier to hand over cash, and spend hours matching cash to orders. That pain is sharp and daily.

```text
Signal                                    Evidence
Cash dominates                            94% of daily transactions are cash; about 85% of
                                          small businesses accept no electronic payments
                                          (MAS, 2026)
Online shopping runs on cash on           579 of 595 online buyers in the PCBS 2023 ICT
delivery                                  survey sample used cash on delivery (PCBS)
Merchants feel it                         A founder of the marketplace Sook.ps wrote that
                                          cash on delivery was the only method available to
                                          them, and that returned parcels cost them
                                          control and market share (The New Arab)
Global tools are closed                   PayPal does not serve Palestinians in the West
                                          Bank or Gaza (Vice)
Trust is the blocker                      Consumers in Hebron and Ramallah focus groups
                                          named fear of fraud and errors (MAS, 2026)
```

Today's workarounds are the real competition: cash on delivery, manual bank transfers confirmed by screenshot, and local gateways that founders describe as costly.

### A.2 Is the market moving?

Yes, globally and locally. Analysts expect biometric payments to grow from $14.65 billion in 2026 to $24.98 billion by 2031 (Mordor Intelligence), and face-based payments from $9.5 billion in 2026 to $37.8 billion by 2033 (Grand View Research). Figure A1 shows both forecasts.

_Figure A1. Global biometric and face payment market forecasts._

Locally, the PMA built the two foundations FacePal needs: iBURAQ for instant transfers, live since July 2024, and iDplus for biometric digital identity, launched in September 2025. In October 2025 the PMA also asked banks to list every service that still relies on SMS codes or second passwords (PMA Circular 134/2025), a sign that face-based approval is where the regulator is heading.

### A.3 Who else is trying

```text
Player                  What it does                       Lesson for FacePal
Mastercard Biometric    Smile-to-pay programme with        Global networks validate face
Checkout                partners such as PopID,            payments; FacePal can align
                        PayByFace, NEC and Fujitsu         with their standards
                        (Mastercard)
Amazon One              Palm payments, closed at retail    Technology alone does not win;
                        on 3 June 2026 citing limited      it must solve a pain people
                        customer adoption (Amazon)         already feel
PMA iDplus              National biometric digital         A partner to build on, not a rival
                        identity, not a checkout (PMA)
Local gateways and      Card and wallet acceptance for     Compete on fewer steps, lower
wallets                 web shops                          cost and no cash on delivery
```

### A.4 Green flags and red flags

```text
Green flags                                     Red flags
Merchants already pay for worse options:        No merchant has paid FacePal yet
```

courier fees, failed deliveries, gateway fees

```text
The pain can be described in one sentence       Customers must be convinced to try a face
                                                check for money
The founder belongs to the community he is      iBURAQ transfers are free today, so the fee
building for                                    needs clear extra value
The regulator is pushing in the same            Deepfake attacks are rising fast and must be
direction                                       beaten from day one
```

### A.5 Four questions before building

1. Can a first version ship in a weekend? Yes, by hand: a payment link that opens the customer's bank app for an iBURAQ request-to-pay, confirmed with the bank's existing face login, and a WhatsApp message to the merchant when the money lands.

2. Does it make customers' lives a little better? Yes: no waiting at home with cash, and the merchant ships faster.

3. Will someone pay? Unproven. This is the question the pilot must answer.

4. Can feedback come quickly? Yes: each pilot merchant sees results within days.

### A.6 The pilot that proves it

Talk to 10 online merchants who use cash on delivery; record what failed deliveries cost them each month. Sign 3 of them to a paid pilot at the planned 0.75% to 1.0% fee. Run the pilot by hand for 4 weeks with one partner bank, using iBURAQ request-to- pay. Measure the share of orders paid before delivery, the return rate and days to cash, against the merchant's previous month. Build the face reader SDK only after at least 3 merchants renew.

## Appendix B. Glossary and sources

```text
Term                        Meaning
FPID                        FacePal Digital ID: the signed, encrypted record
                            that links a customer's payment methods
iDplus (FDID)               The PMA's national Digital Financial Identity, with
                            biometric verification
iBURAQ                      The PMA's instant payment system, running 24/7
Buraq                       The PMA's real-time gross settlement (RTGS)
                            system
rPPG                        Remote photoplethysmography: reading the pulse
                            from tiny skin colour changes on camera
Liveness detection          Checking that a real, present person is in front of
                            the camera
Injection attack            Feeding fake video straight into an app, bypassing
                            the camera
Face embedding              A list of numbers that describes a face and cannot
                            be turned back into a photo
Secure Enclave, StrongBox   Tamper-resistant chips in iPhones and Android
                            phones that hold private keys
Network token               A card-scheme substitute for the 16-digit card
                            number
HSM                         Hardware security module: tamper-resistant
                            hardware for encryption keys
Fuzzy extractor             A research method for deriving a stable key from
                            noisy biometric data
```

Sources:

MAS: Technical and Financial Expert Report, E-Commerce and E-Payments Campaign, 2026 PCBS: Household ICT Survey 2023, payment channels for online purchases PMA Instructions No. 1 of 2024 on the iBURAQ instant payment system PMA Instructions No. 7 of 2024 on the launch of iBURAQ PMA Circular 134/2025 on iDplus phase two

PMA: launch of iDplus, September 2025 IFN: PMA launches iBURAQ, July 2024 Central Banking: iBURAQ volumes to end 2024 Vice: PayPal and Palestinians The New Arab: cash on delivery at Sook.ps Mordor Intelligence: biometric payments market Grand View Research: face-swiping payment market Mastercard: Biometric Checkout Program Amazon One FAQs: discontinuation Visa: tokens surpass physical cards Digital Watch: Entrust 2026 Identity Fraud Report IACR ePrint 2026/1930: fuzzy extractors in practice Survey of face anti-spoofing including rPPG Face presentation attack detection review Attacks on remote pulse detection Account ownership series: World Bank Global Findex, as published by Geofactbook FacePal pitch decks by Amjad Khaliliah: "FacePal: The Future of Payments" and "FacePal Frictionless Payments"
