# FacePal Customer Journey: From First Scan to First Payment

_Author: Amjad Khaliliah, Founder of FacePal and Solution Architect · ​Dec 9, 2026_

> Converted from the original PDF for agents and reviewers. Figures are not reproduced; their captions are kept. Tables are kept as fixed-width blocks.

## In short

A customer sets up FacePal once, in about a minute, inside their own bank app: they confirm who they are, look at the camera for three seconds, and their phone creates a private key that never leaves its secure chip. From then on, paying at a supermarket takes two actions: tap the phone on the POS terminal (or scan its QR code), then look at the phone. The customer's bank sends the money over iBURAQ to the supermarket's bank, the POS prints "Approved" within seconds, and the payment is final and reconciled within one business day.

```text
Moment                            Customer does                     Target time
One-time setup                    Open bank app, consent, look at   About 60 to 90 seconds
                                  the camera, choose account
Each payment                      Tap or scan, then look            5 to 8 seconds at the till,
                                                                    typical
Money credited to the             Nothing                           Within 10 seconds, by
supermarket                                                         iBURAQ rules
Final settlement and              Nothing                           Within 1 business day
```

reconciliation

The example used throughout: a customer of any Palestinian bank pays at a supermarket whose POS terminal and merchant account are with Bank of Palestine. This is an illustrative scenario, not a description of an existing agreement with Bank of Palestine.

### Who and what takes part

```text
Actor                                    Role in the journey
Customer (payer, "A")                    Owns the phone, the face and the bank account
                                         the money comes from
Customer's bank app with the FacePal     Runs setup, reads the payment request,
SDK                                      performs the face check, signs the approval
Customer's bank (bank A)                 Knows the customer, holds the account, checks
                                         balance and limits, sends the payment
Supermarket (payee, "B")                 Sells the goods; its cashier starts the payment
                                         on the POS
POS terminal from Bank of Palestine      Shows the amount and the FacePal request as an
                                         NFC tap point and a QR code; prints the result
Bank of Palestine (bank B, acquirer)     Holds the supermarket's account and credits it
FacePal Gateway                          Creates the payment request, verifies the
                                         signed approval and liveness evidence, scores
                                         risk, routes to bank A
iBURAQ (PMA)                             Moves the money between bank A and bank B in
                                         real time
iDplus (PMA)                             Confirms the customer's digital financial
                                         identity at setup
```

## Part A. Getting FacePal ready

Setup happens once, inside the bank app the customer already uses, and ends with a screen that says "FacePal is ready. You can now pay with a look." The customer never creates a password or types a card number (Figure 1).

_Figure 1. The five setup screens on the customer's phone._

### Setup step by step

```text
 Step                 Customer sees and does          What happens behind the        Time
                                                      screen
 1. Invitation        A "Pay with a look" banner in   App checks that the bank has   3s
                      the bank app, or a prompt       enabled FacePal for this
                      after their first QR payment;   customer
                      taps Activate
 2. Consent           Three short lines on what       Consent recorded with time,    5s
                      happens to their face data;     app version and wording
                      taps Agree                      version
 3. Identity          Nothing new if already          Bank confirms the customer's   0 to
                      verified; otherwise a short     iDplus identity and the        30 s
                      iDplus step                     logged-in session
 4. Device check      Nothing                         App and phone attestation;     1s
                                                      secure chip, camera and OS
                                                      version checked
 5. Face scan         Looks into an oval, turns       Face geometry measured and     5 to 10
                      slightly when asked, holds      turned into a template; rPPG   s
                      still for 3 seconds             pulse and deepfake checks
                                                      prove a live person
Step               Customer sees and does            What happens behind the          Time
                                                     screen
6. Key creation    Sees "Creating your secure        The phone's secure chip          1s
                   key"                              (Secure Enclave or
                                                     StrongBox) creates a key pair;
                                                     the private key can never
                                                     leave the chip
7. Registration    Nothing                           Public key, attestation and      1s
                                                     liveness evidence sent
                                                     through the bank to the
                                                     FacePal Gateway; FPID
                                                     created
8. Accounts and    Confirms the default              Account linked by reference;     10 s
limits             account; can add a card or        cards linked as network
                   wallet; sees the default limits   tokens
9. Ready           "FacePal is ready. You can        FacePal badge appears on the     5s
                   now pay with a look." plus a      app home screen
                   10-second demo
```

_Figure 2. Setup sequence across the phone, the bank, iDplus and FacePal._

### What setup creates, and where it lives

```text
Item                             Lives in                              Leaves the phone?
Face template (numbers           Phone, encrypted with a key held      Never
describing the face)             in the secure chip
Private signing key              Phone's secure chip                   Never; cannot be
                                                                       exported
Public key                       FacePal Gateway, linked to the        Yes, it is public by
                                 FPID                                  design
FPID                             FacePal vault, encrypted              Holds references
                                                                       only
Consent record                   Bank and FacePal                      Yes, as an audit
                                                                       record
```

Linking the face to the right person has two options, to be decided with the PMA and the pilot bank:

1. Privacy first (recommended default): enrolment is accepted only inside a logged-in bank session for a customer whose identity iDplus has already verified, on an attested device. No face image leaves the phone.

2. Higher assurance: during setup, one live selfie is compared once against the customer's iDplus reference photo by iDplus or the bank, then deleted. FacePal never receives or stores it.

### If setup cannot finish

```text
Situation                      What the customer sees         What happens next
Poor light or face not         Live hints: "Move to           Retry immediately
centred                        brighter light", "Bring the
                               phone closer"
Pulse not detected after 3     "We could not confirm a live   Retry after 1 minute; after 5
tries                          face. Try again in better      failures, setup pauses for 24
                               light."                        hours and the bank is alerted
Phone lacks a secure chip or   "This phone cannot use         Customer keeps using
fails attestation              FacePal safely."               normal bank payments
Customer not yet in iDplus     "Verify your identity first"   iDplus step, then return to
                               with a link                    setup
Situation                       What the customer sees            What happens next
Customer prefers not to use     Choice to skip FacePal            Normal bank confirmation
face (for example, a woman                                        stays available; FacePal is
who wears a niqab)                                                never mandatory
```

## Part B. Paying at the supermarket

The customer tells the cashier "FacePal", the cashier presses one key, and the POS turns into a tap point. The customer taps their phone on it, sees the supermarket's name and the amount, looks at the phone, and the POS prints "Approved" (Figure 3).

_Figure 3. The till and the phone during a FacePal payment._

### At the till, step by step

```text
Step   Cashier              Customer                     System                     Time
1      Scans the goods;     Says "FacePal"
```

total ILS 87.50

```text
 2      Presses                                           POS asks the FacePal       0.5 s
        "FacePal" on the                                  Gateway for a payment
        POS                                               request: merchant,
                                                          terminal, amount,
                                                          currency, order
                                                          reference
Step   Cashier         Customer                  System                    Time
3                                                POS shows "Tap or         Instant
                                                 scan to pay with
                                                 FacePal" with the
                                                 amount and the PMA
                                                 "Quick" QR; its NFC
                                                 reader starts
                                                 presenting the same
                                                 request
4                      Taps the phone on the     Phone reads the           1s
                       POS, or scans the QR      request link; the bank
                                                 app opens straight on
                                                 the payment screen
5                      Sees "Supermarket         Face reader runs          1 to 1.5 s
                       name, ILS 87.50, from:    geometry, rPPG pulse,
                       current account" and      deepfake check and
                       looks at the phone        match; secure chip
                                                 signs the approval
6                                                Gateway verifies the      0.3 s
                                                 signature and liveness
                                                 evidence and scores
                                                 risk; sends to bank A
7                                                Bank A checks             0.5 s
                                                 balance, limits and its
                                                 own fraud rules,
                                                 reserves funds, sends
                                                 pacs.008 through
                                                 iBURAQ
8                                                Bank of Palestine         Within 10 s,
                                                 credits the               usually 1 to
                                                 supermarket; iBURAQ       3s
                                                 returns pacs.002
                                                 accepted
9      POS shows and   Phone shows "Paid ILS                               Instant
       prints          87.50" with the receipt
```

"Approved"

### Three ways to send the request to the customer's phone

The POS offers all three at once, so the customer uses whichever suits their phone. The request is the same one-time payment request in every case; only the way it reaches the phone differs (Figure 4).

_Figure 4. Three ways the payment request reaches the phone._

```text
Way                     How it works            Best for               Customer actions
Tap and look            The POS's NFC reader    Android phones and     Tap, look
(recommended)           presents the request    iPhones (iPhones can
                        as an NFC tag holding   read NFC tags even
                        a signed link. The      though Apple limits
                        phone reads the tag;    third-party card
                        the operating system    emulation to certain
                        opens the bank app on   countries)
                        the payment screen
Scan and look           The POS screen or a     Any phone; POS         Open camera or
                        counter stand shows a   without NFC            app, scan, look
                        dynamic QR code in
                        the PMA's unified
                        format, branded
                        "Quick". The customer
                        scans it in the bank
                        app or phone camera
Way                     How it works            Best for                Customer actions
Request to phone        The cashier types the   Phone without NFC       Say number, tap
                        customer's mobile       or camera problems;     notification, look
                        number or alias. The    customer who prefers
                        gateway sends a push    it
                        notification to the
                        customer's bank app;
                        tapping it opens the
                        payment screen
```

Tap and look is the recommended default because no one types anything and the customer never has to unlock or search for an app: tapping opens the payment screen directly.

### How the request reaches the phone, technically

1. The POS calls the FacePal Gateway (through Bank of Palestine's terminal management system or the POS FacePal plug-in) to create a payment request. The gateway returns a request ID that is valid for 120 seconds and is bound to that terminal and amount.

2. The gateway builds a short signed link, for example https://pay.facepal.example/r/7Q1M..., signed with FacePal's key so the app can check it was not forged.

3. The POS presents that link three ways: as an NFC tag (NDEF record) on its contactless reader, as a QR code on its screen, and, when the cashier enters a phone number, as a push notification sent through the customer's bank app.

4. The phone opens the link with the bank app (Android App Links or iOS Universal Links). The app verifies FacePal's signature on the link, fetches the request details from the gateway, and shows the merchant name, terminal location and amount exactly as registered.

5. After the face check, the app returns the signed approval to the gateway, never to the POS. The POS learns the result from the gateway.

_Figure 5. Payment sequence from the cashier's key press to "Approved"._

## How authentication works

Each payment is approved with two factors from different categories, as strong customer authentication requires: something the customer has (the phone's secure chip, holding a key nobody can copy) and something the customer is (their live face). Neither is enough alone. A stolen phone without the owner's face cannot sign, and a photo, mask or deepfake of the face without the phone has nothing to sign with.

### What happens in the 1.5 seconds after the customer looks

1. The camera captures a short burst of frames. On-device models check face geometry against the stored template, read the rPPG pulse signal from tiny colour changes in the skin, and look for signs of a screen replay, mask, deepfake or injected video feed.

2. If every check passes, the operating system releases the private key for one use. The key is configured so it only works after a successful biometric check and only on that phone.

3. The secure chip signs a challenge that describes exactly this payment, then the key locks again.

4. The app sends the signature, the signed challenge and a compact liveness evidence record (scores and model version, never a face image) to the FacePal Gateway.

### What the signature covers

The signed challenge binds the approval to one payment, so it cannot be reused or changed on the way.

```text
Field                  Example                         Why it is signed
Request ID             rq_7Q1M8KZ2                     Ties the approval to one request
Amount and             87.50 ILS                       Changing the amount breaks the
currency                                               signature
Merchant ID and        Supermarket name, Ramallah      Prevents paying a different
name                                                   merchant
Terminal ID            POS 04                          Prevents replay at another till
Source account         Current account token           Bank A debits only the account the
reference                                              customer saw
Nonce                  Random 128-bit value from the   Each approval works once
                       gateway
Timestamp              2026-12-09T17:42:05Z            Expires after 120 seconds
Device and key ID      Key ID registered at setup      Gateway checks against the right
                                                       public key
Liveness evidence      Hash of the scores record       Proves the face check ran for this
hash                                                   payment
```

### Who checks what

```text
Check                                Done by              Fails if
Face match, rPPG liveness,           Phone (FacePal       Not the enrolled person, or not
deepfake and injection detection     SDK)                 a live person
Key release                          Phone's secure       Biometric check not passed on
                                     chip                 this device
Signature valid, nonce unused, not   FacePal Gateway      Tampered, replayed or late
expired, fields match the request                         approval
Device and app integrity             FacePal Gateway      Rooted phone, emulator or
(attestation)                                             modified app
Check                                Done by                Fails if
Risk score 0 to 100                  FacePal Gateway        Score in the High or Critical
                                     (AI model)             band
Account status, balance, limits,     Bank A                 Not enough money, over a limit,
AML screening                                               account blocked
Merchant account can receive         Bank of Palestine      Merchant account closed or
                                                            restricted
```

The face never leaves the phone and is never compared on a server. This keeps the most sensitive data out of every database, and it means a breach at the gateway or a bank exposes no biometric data.

### How the AI risk score decides the path

```text
Score band        What the customer experiences          Action
Low (0 to 39)     Look and pay, nothing extra            Approve
Medium (40        Asked for one more look with a         Step-up liveness, then approve
to 69)            small head turn
High (70 to       "Your bank is checking this            Hold for fraud review in the bank
89)               payment" for up to 15 minutes;         dashboard
                  usually asked to pay another way at
                  the till
Critical (90 to   "Payment declined. Contact your        Decline, freeze FacePal on that
100)              bank."                                 device, alert the bank
```

Signals feeding the score include the distance between this till and the customer's usual locations, a new or recently restored device, payment speed and size compared with the customer's history, the merchant's own fraud history, and how close the liveness scores came to their limits.

## How the money moves from A to B

FacePal never holds the money. It authenticates the customer and passes a verified instruction to the customer's bank; the banks and iBURAQ move the funds (Figure 6).

_Figure 6. Money path from the customer's account to the supermarket's account._

### Path 1: the customer banks somewhere else (most payments)

```text
Step   From and to       Message                What it does            Time
1      FacePal           Verified payment       Hands over the          0.1 s
       Gateway to        instruction (FacePal   signed, risk-scored
       bank A            API)                   payment
2      Bank A internal   Hold on the account    Checks balance,         0.3 s
                                                limits, AML; reserves
                                                ILS 87.50
3      Bank A to         pacs.008 credit        Sends the payment       0.2 s
       iBURAQ            transfer               with merchant and
                                                order reference
4      iBURAQ to Bank    pacs.008               Forwards the            Under 1 s
       of Palestine                             payment to the
                                                merchant's bank
5      Bank of           Credit                 Credits the             Within 10 s of
       Palestine                                supermarket's           step 3, by
                                                account                 iBURAQ rules
6      Bank of           pacs.002 accepted      Confirms the credit;    Under 1 s
       Palestine to                             bank A turns the hold
       iBURAQ to bank                           into a debit
```

A

```text
Step    From and to       Message                What it does            Time
7       Bank A to         Result event           POS prints              Under 1 s
        FacePal                                  "Approved"; phone
        Gateway to POS                           shows the receipt
```

and phone

```text
8       iBURAQ to all     Reconciliation file    Each bank matches       Generated at
        banks                                    its own records         00:00
                                                 against iBURAQ's
9       Buraq RTGS        Net settlement         Banks' settlement       Same or next
                          between banks          positions are covered   business day
                                                 within the RTGS
                                                 windows
```

From the customer's and the supermarket's point of view the payment is done at step 7, a few seconds after the look. Final settlement and reconciliation between the banks completes within one business day when all checks pass.

### Path 2: both accounts are at Bank of Palestine (on-us)

If the customer also banks with Bank of Palestine, no interbank message is needed. Bank of Palestine moves the money between its own two accounts in one booking, usually in under a second, and reports the result back through the gateway. Reconciliation runs in Bank of Palestine's own end-of-day process.

### Path 3: the customer chose a card instead of the account

If the customer picked a linked Visa or Mastercard as the source, the gateway sends the network token, not the card number, to Bank of Palestine as acquirer, which runs a normal card authorisation through the network. The supermarket sees "Approved" in the same few seconds, but its money arrives on the card scheme's settlement schedule (usually one to two business days) and card fees apply. Account-to-account through iBURAQ stays the default because it is faster and cheaper for the merchant.

### What each party gets

```text
Party                          Record
Customer                       Push notification and in-app receipt: merchant,
                               amount, time, reference; the payment appears in
                               the account history immediately
Party                          Record
Supermarket                    POS slip and an entry in its merchant statement
                               with the iBURAQ reference
Bank A and Bank of Palestine   ISO 20022 messages, the reconciliation file, and
                               the FacePal transaction record in the bank
                               dashboard
FacePal                        Transaction metadata, risk score and liveness
                               evidence record; no balances, no face data
```

## When something goes wrong

Every failure follows three rules. The customer is told in plain words what happened and what to do next. The cashier sees a clear result on the POS (Approved, Declined, or Use another method), never a spinning screen. And money is never taken without the merchant being credited: if the outcome is unclear, the bank's hold is released or the payment is confirmed through iBURAQ's status check before anyone is told "done".

### Money and limits

```text
Situation          Detected by     Customer sees       POS shows          What happens to
                                                                          the money
Not enough         Bank A          "Not enough         Waiting, then      Nothing moves
money in the                       balance in          Declined if no
account                            current account.    switch within
                                   Pay from            60 s
                                   another
                                   account?" with a
                                   one-tap switch
                                   to another
                                   linked account
                                   or card
Over the           Bank A          "This is above      Waiting, then      Moves only after
customer's own                     your FacePal        Approved or        the extra
FacePal limit                      limit of ILS X."    Declined           confirmation
                                   Option to
                                   confirm with the
                                   bank app PIN as
                                   well
Situation         Detected by    Customer sees        POS shows         What happens to
                                                                        the money
Over the bank's   Bank A         "Daily limit         Declined: limit   Nothing moves
or iBURAQ daily                  reached. Try
limit                            tomorrow or pay
                                 another way."
Account frozen,   Bank A         "Your bank           Declined          Nothing moves
closed or under                  couldn't
AML review                       complete this
                                 payment.
                                 Contact your
                                 bank." No reason
                                 given at the till
Wrong amount      Customer, on   Customer sees        Cancelled by      Nothing moves;
entered by        the phone      the amount           customer          cashier re-enters
cashier           screen         before looking
                                 and taps Cancel
```

### Identity and fraud

```text
 Situation         Detected by      Customer sees         POS shows      What happens
                                                                         next
 Face does not     Phone            "Face not             Waiting        After 3 failures:
 match                              recognised." Two                     FacePal locked
 (someone else                      more tries                           on this phone
 holding the                                                             until the owner
 phone)                                                                  unlocks it in the
                                                                         bank app with
                                                                         their PIN
 Liveness fails    Phone            "We couldn't          Declined       Attempt logged
 (photo, screen,                    confirm a live                       as face fraud
 mask,                              face."                               (types FF-01 to
 deepfake,                                                               FF-09) and
 injected video)                                                         shown in the
                                                                         bank dashboard;
                                                                         repeated
                                                                         attempts freeze
                                                                         FacePal on the
                                                                         device
Situation         Detected by     Customer sees        POS shows     What happens
                                                                     next
Risk score High   Gateway         "Your bank is        Use another   Held up to 15
(70 to 89)                        checking this        method        minutes for a
                                  payment."                          fraud analyst;
                                                                     released or
                                                                     declined
Risk score        Gateway         "Payment             Declined      FacePal
Critical (90 to                   declined. Contact                  suspended on
100)                              your bank."                        the device; bank
                                                                     fraud team
                                                                     alerted
Rooted phone,     Gateway         "FacePal can't run   Declined      FacePal disabled
emulator or       (attestation)   safely on this                     on that device
modified app                      phone."                            until it passes
                                                                     attestation again
Replayed or       Gateway         Nothing; the real    Declined      Logged as an
altered           (signature,     customer is not                    attack; merchant
approval          nonce,          involved                           and terminal
                  timestamp)                                         flagged for
                                                                     review
Fake POS or       Phone (link     "This payment        n/a           No payment
fake QR code      signature       request is not                     screen opens;
                  check)          genuine. Don't                     report sent to
                                  pay."                              FacePal and
                                                                     Bank of
                                                                     Palestine
Lost or stolen    Customer        Customer calls       n/a           Device key
phone             reports it      the bank or uses                   revoked at once;
                                  the bank's web                     a thief still
                                  banking to                         cannot pay
                                  disable FacePal                    because they
                                                                     lack the owner's
                                                                     live face
 Situation           Detected by      Customer sees       POS shows     What happens
                                                                        next
 Customer            Customer         Customer can        Approved      Payment held
 forced to pay                        look at the phone   (appears      and bank alerted
 under threat                         with a pre-agreed   normal)       silently; optional
                                      "duress" action                   feature, off by
                                      (for example, a                   default
                                      set head tilt) if
                                      enabled
```

### Connection and timing

```text
Situation            Detected by      Customer sees      POS shows     What happens
                                                                       next
Customer's           Phone            "No                Waiting       Phone shows a
phone has no                          connection. Pay                  one-time code
internet                              with the QR                      valid for 60 s
                                      offline code?"                   that the POS
                                                                       scans and sends
                                                                       online; if the POS
                                                                       is online the
                                                                       payment
                                                                       completes,
                                                                       otherwise use
                                                                       another method
Push notification    Gateway (no      Nothing            "Ask the      Cashier falls
not delivered        open in 15 s)                       customer to   back to tap or
                                                         tap or scan   QR
                                                         instead"
Customer does        Gateway          Request            Expired       Cashier starts
not respond                           expires                          again if needed
```

within 120 s

```text
Cashier cancels      POS              "The shop          Cancelled     Any signature
while the                             cancelled this                   arriving later is
customer is                           payment."                        rejected
```

looking

```text
Situation            Detected by          Customer sees      POS shows       What happens
                                                                             next
Customer taps        Gateway              One payment        One result      The duplicate
twice, or the POS    (idempotency         only                               returns the first
retries              key)                                                    result; nothing is
                                                                             charged twice
iBURAQ status        Bank A               "Confirming        Pending         Bank A sends a
unknown                                   your                               pacs.028 status
(timeout after                            payment..." for                    request; POS
sending                                   up to 30 s                         gets the
pacs.008)                                                                    confirmed
                                                                             result. If still
                                                                             unknown,
                                                                             customer told
                                                                             "We'll confirm by
                                                                             notification" and
                                                                             money is
                                                                             returned
                                                                             automatically if
                                                                             the credit did
                                                                             not happen
Merchant's bank      Bank of              "Payment didn't    Declined        Bank A releases
rejects the credit   Palestine            go through. You                    the hold
                     (pacs.002            weren't
                     rejected)            charged."
Supermarket's        Cashier              n/a                No FacePal      Customer pays
internet or POS is                                           option          with card or
down                                                                         cash; FacePal
                                                                             does not work
                                                                             fully offline by
                                                                             design
```

### After the payment

```text
Situation                        How it is handled
Refund for returned goods        Cashier selects the original sale on the POS and
                                 refunds; Bank of Palestine sends a new iBURAQ
                                 credit back to the customer's account, usually
                                 within seconds
Situation                      How it is handled
Paid twice or wrong amount     Customer disputes in the bank app; bank A sends a
                               recall (camt.056) to Bank of Palestine, which needs
                               the payee's approval and must be requested within
                               3 days under iBURAQ instructions
"I didn't make this payment"   Bank reviews the FacePal evidence (device,
                               signature, liveness scores, location); if fraud is
                               confirmed, the bank handles the refund under its
                               own policy and PMA consumer-protection rules
Receipt lost                   Receipt stays in the bank app and the merchant
                               statement; the bank dashboard can find it by
                               reference, amount or time
```

## Making it as frictionless as possible

Friction at a till is counted in actions and seconds, and in moments where the customer has to think. The design removes every step that does not protect the customer (Figure 7).

_Figure 7. Customer actions and typical time at the till, by payment method._

```text
Friction point                               How FacePal removes it
Finding and unlocking the right app          Tapping the POS opens the bank app straight
                                             on the payment screen; the face check also
                                             unlocks it
Typing a PIN, OTP or card number             None; the look replaces them
Friction point                              How FacePal removes it
Checking that the amount and shop are       Merchant name, logo, branch and amount fill
right                                       the screen in large type before the look
Choosing an account each time               Default account preselected; a switch is one
                                            tap
Waiting with no feedback                    Haptic tick after the tap, a progress ring during
                                            the look, a sound and green tick on success;
                                            POS updates at the same moment
Explaining FacePal to the cashier           One "FacePal" key on the POS; the cashier only
                                            says "Tap or scan, please"
Setting up                                  Done once inside the bank app the customer
                                            already uses, in about a minute, with no new
                                            account or password
Paying small amounts                        Below a low-value threshold set by the bank, a
                                            Low risk score needs no step-up, ever
Accessibility                               Voice prompts and large text follow the phone's
                                            accessibility settings; customers who cannot or
                                            prefer not to use face keep the PIN option
Arabic and English                          All screens follow the phone language, Arabic
                                            right-to-left by default
```

### Design targets for the pilot

```text
Measure                                            Target
Setup completion rate for customers who start it   At least 85%
Median setup time                                  Under 75 seconds
Median time from tap to "Approved"                 Under 6 seconds
First-look success rate                            At least 97%
Payments needing step-up                           Under 5%
Wrongly declined genuine payments                  Under 0.5%
```

## Why it is safe

Safety comes from layers that each stop a different attack, so breaking one layer is not enough to steal money.

```text
Attack                                        What stops it
Someone holds up a photo or video of the      rPPG pulse detection and screen-replay
customer                                      checks on the phone
3D mask or deepfake                           Deepfake and texture models; step-up head
                                              turn when the score is close to the limit
Injecting a fake camera feed into the app     App attestation plus virtual-camera and
                                              hook detection; the key is only released
                                              after a check by the trusted OS biometric
                                              path
Stealing the phone                            The thief needs the owner's live face; the
                                              owner can revoke the device key from the
                                              bank at any time
Copying the key to another phone              The private key cannot leave the secure chip
Intercepting and changing the payment         Every field is signed; any change breaks the
                                              signature
Replaying an old approval                     One-time nonce, 120-second expiry, terminal
                                              binding
Fake QR code or POS                           Request links are signed by FacePal and
                                              checked by the app before any payment
                                              screen opens
Breach of the FacePal servers                 No face data and no account numbers are
                                              stored there; only public keys, tokens and
                                              metadata
Insider at a bank or at FacePal               Maker-checker for every money-moving
                                              action in the dashboard; complete audit log;
                                              no access to face data
Account takeover at setup                     Setup only inside an authenticated bank
                                              session, tied to the iDplus-verified identity
                                              and an attested device; the bank notifies the
                                              customer on every new FacePal device
```

### Privacy commitments to the customer

1. The face template stays encrypted on the phone and is deleted when FacePal is turned off or the app is removed.

2. No face image is ever sent to FacePal, the bank or the merchant during payments.

3. The supermarket sees only the result and a reference, never the customer's account number or identity.

4. The customer can see every FacePal payment and every enrolled device in the bank app, and can switch FacePal off in one tap.

## Assumptions and open points

```text
Item               Assumption in this document                  To confirm with
POS capability     Bank of Palestine POS terminals can run a    Bank of Palestine terminal
                   FacePal plug-in or be updated to show        team
                   the request as NFC tag and QR
QR format          The request QR follows the PMA's unified     PMA
                   QR specifications (Instructions No. 2 of
                   2023) and carries the "Quick" brand
                   required by Circular No. 5 of 2025
iPhone tap         Reading an NFC tag works on iPhones          Apple developer terms at
                   generally; full card-emulation (HCE)         launch
                   payments are not used, because Apple
                   currently grants that entitlement only in
                   specific markets such as the EEA and the
                   US
Limits             Per-payment and daily limits are set by      Each participating bank,
                   each bank within PMA rules; examples in      PMA
                   this document are illustrative
Face-to-identity   Privacy-first default (no server-side face   PMA, pilot bank
link               comparison); higher-assurance option
                   needs PMA approval
Duress gesture     Optional and off by default; needs           Pilot bank, customer
                   usability testing before enabling            research
Offline code       The phone can sign offline because the       FacePal engineering
                   signed request link carries the nonce; the
                   POS must be online
Item                Assumption in this document                 To confirm with
Bank of Palestine   Used as an example acquirer only; no        n/a
                    agreement is implied
```

### Glossary

```text
Term                                    Meaning
FPID                                    FacePal ID: the customer's encrypted FacePal
                                        record holding references to linked accounts,
                                        cards and wallets
iBURAQ                                  The PMA's instant payment system connecting
                                        Palestinian banks and e-wallets
iDplus                                  The PMA's digital financial identity service
rPPG                                    Remote photoplethysmography: reading the pulse
                                        from small colour changes in facial skin seen by
                                        the camera
Secure Enclave, StrongBox               Hardware-protected key stores in iPhones and
                                        Android phones
Attestation                             A signed statement from Apple or Google that the
                                        app and phone are genuine and unmodified
pacs.008, pacs.002, pacs.028,           ISO 20022 messages for a credit transfer, its
camt.056                                status report, a status request, and a recall
                                        request
Network token                           A substitute card number issued by Visa or
                                        Mastercard for one device or merchant
On-us                                   A payment where payer and payee bank at the
                                        same bank
Step-up                                 An extra check asked for only when risk is higher
```

### Sources

1. Palestine Monetary Authority, Instructions No. 1 of 2024 on the instant payment system (10-second credit, 00:00 reconciliation, 3-day recall).

2. Palestine Monetary Authority, Instructions No. 2 of 2023 regarding the issuance of QR codes, and Circular No. 5 of 2025 on instant payment services and the "Quick" brand (regalert.today summaries).

3. Central Banking, "Palestinian Monetary Authority launches instant payment system" and "Payment services development: Montran" (iBURAQ launch, ISO 20022, QR initiation).

4. World Bank, "E-payments as a pathway to growth" (support for iBURAQ and the national QR standard), December 2024.

5. Apple Developer, "HCE-based contactless NFC transactions for apps" (HCE entitlement regions and requirements).

6. Arab Islamic Bank and Palestine Islamic Bank iBURAQ service pages (example bank limits and QR activation).
