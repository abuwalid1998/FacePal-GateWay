# FacePal Bank Dashboard: Business Requirements Document

_Author: Amjad Khaliliah, Founder of FacePal and Solution Architect · ​Dec 9, 2026_

> Converted from the original PDF for agents and reviewers. Figures are not reproduced; their captions are kept. Tables are kept as fixed-width blocks.

## Document control

```text
Field                    Value
Document                 FacePal Bank Dashboard: Business Requirements
                         Document (BRD)
Version                  1.0
Status                   Draft for review
Field                  Value
Author                 Amjad Khaliliah, Founder of FacePal and Solution
                       Architect
Classification         Confidential: FacePal and partner banks
Related documents      FacePal: Pay With a Look (solution architecture);
                       Instant Payments Platform: Solution Architecture
Version   Date           Author              Change
1.0       9 Dec 2026     Amjad Khaliliah     First release
```

Approvals required before build:

```text
Role                    Organisation       Decision                        Name        Date
Product owner           FacePal            Approve scope                   Amjad
                                                                           Khaliliah
Head of digital         Partner bank       Approve business
channels                                   requirements
Head of fraud and       Partner bank       Approve fraud and case
AML                                        requirements
Chief information       Partner bank       Approve security and access
security officer                           requirements
Head of payments        Partner bank       Approve resolution and
operations                                 reconciliation requirements
Compliance officer      Partner bank       Approve PMA and reporting
                                           requirements
```

## Executive summary

The FacePal Bank Dashboard is the web console that partner-bank staff use to watch, investigate and fix every FacePal payment their customers make. It connects to the FacePal Gateway and shows each payment's live journey as an animation, from the customer's face check through the bank's core and iBURAQ to the merchant's bank.

It does seven jobs:

1. Monitor: live and historical statistics on volume, value, success rate, speed and fraud.

2. Replay: an animated view of any single payment, step by step, with timings and messages.

3. Detect: face recognition results, face fraud attempts and fraud scores, shown only to roles allowed to see them.

4. Resolve: fix stuck or failed payments, send status inquiries, raise recalls and refunds, and manage fraud cases, with a second person approving sensitive actions.

5. Report: a catalogue of 32 operational, fraud, financial, regulatory and audit reports, scheduled or on demand.

6. Configure: integration settings for PMA services, the bank's mobile app SDK and the FacePal Gateway, with a live status page for each PMA service.

7. Control: role-based access, single sign-on, multi-factor login and a complete audit trail.

The dashboard never shows a customer's face. FacePal does not upload face images or templates, so the dashboard displays scores, check results and device evidence instead. This keeps the bank outside biometric data storage while still letting analysts judge each case.

This BRD is written to be built from directly. Every requirement has an ID, a priority and an acceptance test, and the gateway contract in section "FacePal Gateway integration contract" defines the APIs and events the dashboard consumes.

## Business objectives and success measures

The dashboard succeeds if bank staff can see a problem within a minute, understand it within five, and fix it without leaving the console. Targets apply from the end of the pilot.

```text
ID            Objective                      Measure                        Target
BO-           Give banks real-time           Delay between a gateway        Under 2 seconds
01            visibility of FacePal          event and its display          (p95)
              payments
BO-           Resolve failed and stuck       Median time from exception     Under 30 minutes
02            payments quickly               raised to resolved             in working hours
BO-           Stop face fraud before         Share of confirmed face        99% or more
03            money moves                    fraud attempts blocked
                                             before debit
BO-           Cut fraud investigation time   Median time to close a fraud   Under 1 business
04                                           case                           day
ID         Objective                      Measure                          Target
BO-        Make reconciliation            Payments matched to the          99.5% or more
05         automatic                      iBURAQ reconciliation file
                                          without manual work
BO-        Meet PMA and audit needs       Regulatory and audit reports     100% of required
06         without spreadsheets           produced from the                reports
                                          dashboard
BO-        Keep integrations healthy      Time to detect a PMA or          Under 1 minute
07                                        mobile SDK fault
BO-        Give each person only what     Access reviews passed with       100% at each
08         their job needs                no excess permissions            quarterly review
BO-        Make onboarding a new          Time from signed contract to     Under 4 weeks
09         bank fast                      dashboard live for a new
                                          bank
```

## Scope, assumptions, constraints and dependencies

The dashboard covers everything a partner bank needs to run FacePal day to day; FacePal's own internal operations console is a separate product.

In scope:

Overview statistics and live monitoring of FacePal payments for one bank (multi-bank view for FacePal staff only) Animated replay of any payment's journey Transaction search, detail and export Face recognition results, face fraud attempts and fraud scores Alert queues and fraud case management Exception handling: repair, retry, status inquiry, recall, refund, dispute Merchant view: merchants that receive FacePal payments into the bank's accounts Customer FacePal profile view: enrolment, linked devices, FPID links, limits, block and unblock Report catalogue, scheduling and distribution Integration settings and live status: PMA services, bank mobile app SDK, FacePal Gateway Users, roles, permissions, single sign-on, multi-factor login, audit trail Arabic and English, right-to-left and left-to-right layouts

Out of scope:

Changing the bank's core banking system, payment orchestrator or ledger Displaying or storing face images, video or face templates Customer-facing screens (the bank's mobile app owns these) Merchant self-service portal (FacePal's merchant portal owns this) Card scheme dispute systems; the dashboard records the case and links out

Assumptions:

1. Each bank has its own isolated dashboard tenant; one bank never sees another bank's data.

2. The FacePal Gateway is the single source of truth for payment and face-check events; the dashboard reads from it and sends actions to it.

3. The bank's identity provider supports OpenID Connect or SAML 2.0 for single sign-on.

4. iBURAQ rules apply as published in PMA Instructions No. 1 of 2024: crediting within 10 seconds, 24/7 operation, a daily reconciliation file at 00:00, and recall requests within 3 days.

5. Amounts are shown in the payment currency; the default display currency is the Israeli new shekel (ILS), with USD and JOD supported.

Constraints:

Face data stays on the customer's phone; the dashboard receives only scores, results and evidence metadata. Money movement actions (recall, refund, manual retry) must go through the bank's payment orchestrator, never directly to iBURAQ. Data residency follows PMA rules and the bank's own policy; hosting region is agreed per bank.

Dependencies:

```text
Dependency                                  Owner               Needed for
FacePal Gateway APIs and event stream       FacePal             All modules
```

(v1)

```text
FacePal bank connector installed at the     Bank IT with        Actions on payments
bank                                        FacePal
iBURAQ participant connectivity and         Bank with PMA       Payment status,
reconciliation file access                                      reconciliation
Dependency                                  Owner               Needed for
iDplus integration                          Bank with PMA       Enrolment status, identity
                                                                link
Bank identity provider                      Bank IT             Sign-on and roles
Bank SIEM                                   Bank security       Audit log forwarding
Bank email, SMS or chat channel             Bank IT             Alerts and report delivery
```

## Users, roles and permissions

Access is role based, least privilege by default, and every sensitive action needs a second person. Eleven standard roles cover a bank's teams; a bank administrator can clone a role and adjust it, but cannot grant a permission the matrix marks as forbidden for that role family.

```text
Code     Role                     Typical holder        Main job in the dashboard
ADM      Bank administrator       IT access             Users, roles, sign-on settings; no
                                  management            payment actions
VWR      Operations viewer        Branch or channel     Watch statistics and payments,
                                  staff                 read only
OPS      Payments operations      Payments              Fix failed payments, send
         officer                  operations            inquiries, raise recalls and
                                                        refunds (maker)
SUP      Payments operations      Payments              Approve recalls, refunds and
         supervisor               operations lead       manual retries (checker)
FRA      Fraud analyst            Fraud team            Work fraud alerts and face fraud,
                                                        build cases, block temporarily
FRM      Fraud manager            Head of fraud         Confirm fraud, close cases,
                                                        unblock, propose threshold
                                                        changes
CMP      Compliance and AML       Compliance            AML alerts, suspicious
         officer                                        transaction report drafts,
                                                        regulatory reports
CSA      Customer support         Call centre           Find a customer's payment and
         agent                                          explain its status
Code     Role                         Typical holder               Main job in the dashboard
ENG      Integration engineer         Bank IT                      PMA, mobile SDK and gateway
                                                                   settings and health; no customer
                                                                   data
AUD      Auditor                      Internal audit, risk         Read everything including the
                                                                   audit log; no actions
EXE      Executive                    Management                   Statistics and reports,
                                                                   aggregated only
```

Permission matrix. V = view, A = act (maker), P = approve (checker), M = masked view, a dash = no access.

```text
Permission             ADM   VWR   OPS      SUP    FRA        FRM     CMP    CSA    ENG       AUD   EXE
Overview statistics    V     V     V        V      V          V       V      V      V         V     V
Transaction list and   —     M     V        V      V          V       V      M      —         M     —
```

detail

```text
Unmasked customer      —     —     V        V      V          V       V      V      —         —     —
```

name, account, phone

```text
Journey animation      —     V     V        V      V          V       V      —      V         V     —
```

and message trail

```text
Face check results     —     —     V        V      V          V       V      —      —         V     —
```

(scores and checks)

```text
Fraud scores and       —     —     —        —      V          V       V      —      —         V     —
```

reasons

```text
Face fraud queue       —     —     —        —      V          V       V      —      —         V     —
Work fraud alerts      —     —     —        —      A          A       A      —      —         —     —
```

and cases

```text
Confirm fraud and      —     —     —        —      A          P       P      —      —         —     —
```

close case

```text
Block customer         —     —     —        —      A          A       A      A      —         —     —
```

FacePal or device (temporary)

```text
Unblock customer or    —     —     —        —      A          P       —      —      —         —     —
```

device

```text
Send status inquiry    —     —     A        A      A          A       —      —      —         —     —
```

(pacs.028)

```text
Repair and resubmit    —     —     A        P      —          —       —      —      —         —     —
```

payment

```text
Permission            ADM   VWR   OPS   SUP   FRA   FRM   CMP    CSA   ENG    AUD   EXE
Request recall or     —     —     A     P     A     P     —      —     —      —     —
```

refund

```text
Suspend merchant      —     —     —     —     A     P     A      —     —      —     —
Run and schedule      —     V     A     A     A     A     A      —     A      A     A
```

reports

```text
Regulatory and        —     —     —     —     —     V     A      —     —      V     —
```

suspicious transaction reports

```text
Export data to file   —     —     A     A     A     A     A      —     —      A     A
PMA integration       —     —     —     —     —     —     —      —     A      V     —
```

settings

```text
Mobile SDK settings   —     —     —     —     —     P     —      —     A      V     —
FacePal Gateway       —     —     —     —     —     —     —      —     A      V     —
```

settings and keys

```text
Integration status    V     V     V     V     V     V     V      V     V      V     V
```

page

```text
Users and roles       A     —     —     —     —     —     —      —     —      V     —
Audit log             V     —     —     —     —     —     V      —     —      V     —
```

Access rules:

1. A maker can never approve their own action; the dashboard hides the Approve button from the person who made the request.

2. Role changes need a second administrator's approval, and a user cannot change their own roles.

3. Fraud scores, reasons and face fraud details are hidden from support agents; they see only the status "Under review".

4. Masked fields show the last 4 characters of account numbers and phone numbers, and the first name initial only.

5. Mobile SDK changes that weaken face checks (for example, a lower liveness threshold) need fraud manager approval.

6. FacePal support staff get access only through break-glass: a time-limited session of up to 4 hours, approved by the bank administrator, with every screen they open logged.

7. Access is reviewed every quarter; accounts unused for 60 days are disabled automatically.

## Dashboard map

The dashboard has twelve modules in a left-hand menu, grouped as Watch, Investigate, Act, Report and Configure (Figure 1). Each user sees only the modules their role allows.

_Figure 1. Dashboard modules and their main screens._

```text
Group         Module                 Main screens
Watch         1. Overview            Key figures, trend charts, health strip, top alerts
Watch         2. Live monitor        Animated flow of payments in real time, filters,
                                     pause and replay
Investigate   3. Transactions        Search, list, transaction detail, journey replay,
                                     message trail
Investigate   4. Face recognition    All face checks, face check detail, face fraud
                                     attempts
Investigate   5. Fraud centre        Alert queue, fraud scores, cases, watchlists, rules
                                     and thresholds
Investigate   6. Customers           FacePal profile, devices, linked payment methods,
                                     limits, history
Investigate   7. Merchants           Merchant list, merchant detail, risk level,
                                     suspension
Act           8. Exceptions          Resolution queue, approvals inbox, recalls, refunds,
                                     disputes
Report        9. Reports             Catalogue, run, schedule, history, downloads
Group         Module                    Main screens
Configure     10. Integrations          PMA services, PMA status page, bank mobile app
                                        SDK, FacePal Gateway
Configure     11. Administration        Users, roles, sign-on, audit log, bank settings
All           12. Notification centre   Alerts and approvals addressed to the user
```

The overview screen (Figure 2) is the landing page. It answers three questions at a glance: is everything running, how much is flowing, and what needs attention now.

_Figure 2. Overview screen mockup._

## Functional requirements

Each requirement has an ID, a priority and an acceptance test. Priorities: Must = needed for pilot launch; Should = needed for general release; Could = later release. Requirements for the animation, face and fraud, resolution, reports and integrations modules sit in their own sections below.

### Overview (OV)

```text
ID    Requirement                            Priority   Acceptance criteria
OV-   Show key figures for the selected      Must       Figures match the transaction
01    period: payment count, value,                     report for the same period to the
      success rate, median time to credit,              last unit
```

face check pass rate, fraud blocked count and value, open exceptions, open fraud cases

```text
OV-   Period selector: last 15 minutes, 1    Must       Changing the period refreshes
02    hour, today, yesterday, 7 days, 30                every widget within 3 seconds
```

days, custom range; time zone Asia/Hebron by default

```text
OV-   Trend charts: payments per minute      Must       Hover shows exact values; charts
03    or hour, value, success rate, and                 offer a table view
```

time to credit (p50 and p95)

```text
OV-   Breakdown by channel (online, in-      Should     Each breakdown sums to the
04    store QR), funding source                         overview total
```

(account, card token, wallet), merchant category and customer segment

```text
OV-   Health strip showing FacePal           Must       A status change appears within 60
05    Gateway, bank connector, iBURAQ,                  seconds
```

iDplus, Buraq RTGS and mobile SDK status in green, amber or red

```text
OV-   "Needs attention" panel: top 10        Must       Clicking an item opens it; the list
06    open items across exceptions,                     respects the user's role
```

fraud alerts and approvals waiting for this user

```text
OV-   Compare with previous period,          Should     Change percentage is correct to
07    shown as a change percentage on                   one decimal place
```

each key figure

```text
OV-   Auto-refresh every 30 seconds          Must       Refresh does not reset filters or
08    with a pause control                              scroll position
```

### Live monitor (LM)

```text
ID     Requirement                           Priority   Acceptance criteria
LM-    Stream payments in real time from     Must       A payment appears within 2
01     the gateway event stream and                     seconds of its first gateway event
```

animate each one along the journey (see "Transaction journey animation")

```text
LM-    Filter the live view by status,       Must       Filters apply without reloading the
02     channel, merchant, amount range,                 page
```

fraud score band and face check result

```text
LM-    Pause, resume and slow the stream     Must       Paused payments queue and play
03     (1x, 0.5x, 0.25x)                                in order on resume
LM-    Highlight failed, stuck and blocked   Must       A failed payment stays visible until
04     payments in place and keep them                  a user clicks Acknowledge
```

on screen until acknowledged

```text
LM-    Show throughput gauges:               Should     Gauge values match gateway
05     payments per second now, peak                    metrics within 5%
```

today, and the configured capacity

```text
LM-    Wallboard mode: full-screen, no       Could      Wallboard shows no names,
06     customer data, large type, for                   accounts or phone numbers
```

operations rooms

### Transactions (TX)

```text
ID    Requirement                            Priority   Acceptance criteria
TX-   Search by FacePal payment ID, end-     Must       Any single key finds the payment in
01    to-end ID, iBURAQ reference,                      under 2 seconds over 13 months of
      customer account, FPID, phone,                    data
```

merchant, amount, date range and status

```text
TX-   Result list with sortable columns,     Must       Saved filters persist per user
02    saved filters and column chooser
ID    Requirement                            Priority   Acceptance criteria
TX-   Transaction detail: parties, amount,   Must       Every status change shows who or
03    fees, funding source, channel,                    what made it and when, to the
      device, face check summary, fraud                 millisecond
```

score (if permitted), status history with timestamps, and links to cases and exceptions

```text
TX-   Journey replay of the payment as       Must       Replay timings equal the recorded
04    an animation, with each step's                    event timestamps
```

duration

```text
TX-   Message trail: the ISO 20022           Must       Raw XML matches what the bank
05    messages exchanged (pacs.008,                     connector logged, byte for byte
```

pacs.002, pacs.028, camt.056, camt.029), shown formatted and as raw XML

```text
TX-   Signature evidence: device key ID,     Must       A tampered approval shows
06    attestation result, approval                      "Signature invalid" in red
```

signature validity, challenge time

```text
TX-   Notes and attachments on a             Should     Notes are timestamped and cannot
07    payment, visible to permitted roles               be edited after 15 minutes
TX-   Export the current list to CSV or      Must       Export respects masking rules and
08    Excel, up to 100,000 rows, masked                 is recorded in the audit log
```

by role

### Customers (CU)

```text
ID    Requirement                            Priority   Acceptance criteria
CU-   Customer FacePal profile:              Must       No card number or face data
01    enrolment date, iDplus link status,               appears anywhere
```

FPID status, linked payment methods (token references only), limits, consent date

```text
CU-   Devices: model, OS, SDK version,       Must       Each device shows its last 10 face
02    enrolment date, last used,                        checks
```

attestation history, status

```text
ID     Requirement                           Priority   Acceptance criteria
CU-    Block or unblock FacePal for a        Must       A block takes effect at the
03     customer or a single device, with a              gateway within 5 seconds
```

reason code

```text
CU-    Change customer FacePal limits        Should     A limit above the iBURAQ cap is
04     within the bank's product limits                 refused with a clear message
```

and iBURAQ caps

```text
CU-    Payment history and face check        Must       History matches transaction
05     history for the customer                         search for the same customer
CU-    Re-enrolment request: force the       Should     Next payment attempt triggers
06     customer to enrol their face again               enrolment in the app
```

on next use

### Merchants (ME)

```text
ID     Requirement                           Priority   Acceptance criteria
ME-    List merchants receiving FacePal      Must       Totals match the merchant
01     payments into the bank's accounts,               settlement report
```

with volume, value, refund rate and risk level

```text
ME-    Merchant detail: account, category,   Must       All counts link to the filtered
02     onboarding date, fee plan, recent                transaction list
```

payments, refunds, disputes, fraud alerts

```text
ME-    Suspend or reinstate a merchant       Must       Suspension blocks new payments
03     from receiving FacePal payments,                 within 5 seconds
```

with approval

### Notification centre (NT)

```text
ID    Requirement                            Priority   Acceptance criteria
NT-   In-app notifications for alerts,       Must       Notifications appear within 5
01    approvals and report completions                  seconds
```

addressed to the user or their role

```text
ID    Requirement                             Priority   Acceptance criteria
NT-   Delivery by email, SMS or the           Should     A critical alert reaches the on-call
02    bank's chat tool per alert type and                role by SMS within 60 seconds
```

severity, configurable per role

```text
NT-   Escalation when an alert is not         Must       Escalation follows the rules in
03    acknowledged within its service                    "Business rules and service levels"
```

level

### Administration and audit (AD)

```text
ID     Requirement                            Priority   Acceptance criteria
AD-    Single sign-on with the bank's         Must       No local passwords exist for bank
01     identity provider (OpenID Connect                 users
```

or SAML 2.0); multi-factor login required for all users

```text
AD-    User management: create, disable,      Must       An unapproved role change has no
02     assign roles, with approval by a                  effect
```

second administrator

```text
AD-    Role management: standard roles,       Must       Granting a fraud-score permission
03     cloned custom roles, permission                   to CSA is refused
```

matrix editor that enforces forbidden combinations

```text
AD-    Session rules: 15-minute idle          Must       Idle sessions end after 15 minutes
04     timeout, 8-hour maximum session,
```

one active session per user

```text
AD-    Audit log of every login, view of      Must       Audit entries cannot be edited or
05     unmasked data, action, approval,                  deleted by any role
```

export, setting change and report run, with user, time, IP, before and after values

```text
AD-    Audit log forwarding to the bank's     Must       Entries reach the SIEM within 60
06     SIEM in near real time (syslog or                 seconds
```

HTTPS)

```text
AD-    Bank settings: bank name, logo,        Must       Holidays affect business-day
07     time zone, currencies, business                   service levels
```

days and holidays, masking rules

### Common (CM)

```text
ID       Requirement                           Priority   Acceptance criteria
CM-      Full Arabic and English interfaces,   Must       Every screen, report and email
01       with right-to-left layout in Arabic              exists in both languages
CM-      Global search bar for payment ID,     Must       Results grouped by type within 2
02       FPID, account, phone or merchant                 seconds
CM-      Deep links: every payment, case,      Must       A user without access sees "Not
03       alert and report has a shareable                 permitted"
```

URL that respects permissions

```text
CM-      Accessibility to WCAG 2.2 level AA    Should     Independent accessibility audit
04                                                        passes
```

## Transaction journey animation

Each payment is drawn as a glowing dot that travels through six stations, from the customer's phone to final settlement, and changes colour when something goes right or wrong (Figure 3). The same animation runs live in the Live monitor and as a replay on any transaction's detail page.

_Figure 3. Journey animation storyboard._

The six stations and the gateway events that move a payment between them:

```text
Station         What happens there         Event that enters it            Event that leaves
                                                                           it
1. Customer     Face check: capture,       face_check.started              approval.signed
phone           geometry, rPPG,
                deepfake check,
                match, signing
2. FacePal      Signature, liveness        approval.signed                 risk.scored
Gateway         evidence and AI risk
                score verified
3. Bank         Connector                  payment.submitted_to_bank       bank.accepted
                verification, limits,
                bank fraud engine,
                funds reserved
4. iBURAQ       pacs.008 sent,             iburaq.sent                     iburaq.accepted
                pacs.002 received
5.              Merchant account           iburaq.accepted                 merchant.credited
Merchant's      credited, merchant
bank            notified
6. Settled      Reconciled against         merchant.credited               payment.final
                the iBURAQ file and
                fee billed
```

States and how they look:

```text
State         Colour and shape                           Meaning
In            FacePal blue dot with a soft pulse         Moving normally
```

progress

```text
Completed     Teal dot with a tick, fades after 3        Merchant credited
              seconds in live view
Slow          Amber ring around the dot                  A station took longer than its
                                                         threshold
Step-up       Amber dot with a key icon                  Customer asked for a second factor
Unknown       Amber dot, pulsing, with a running         No answer from iBURAQ; status
              timer                                      inquiry pending
State           Colour and shape                              Meaning
Blocked         Red dot with a shield icon, stops at the      Stopped by a face check or fraud
                station that blocked it                       rule
Failed          Red dot with a cross                          Rejected by the bank or iBURAQ
```

Animation requirements:

```text
ID        Requirement                              Priority    Acceptance criteria
AN-       Draw the six stations as a left-to-      Must        Counters equal the number of
01        right track (right-to-left in Arabic),               dots at each station
          each with a live counter of
          payments currently there
AN-       Move each payment's dot between          Must        Replay of a 4.2-second payment
02        stations at the speed of its real                    lasts 4.2 seconds at 1x
          event timestamps in replay, and in
          real time in live view
AN-       Show each station's time for the         Must        Badge values equal event time
03        payment as a small badge after the                   differences to 10 ms
          dot passes
AN-       Replay controls: play, pause, step       Must        Stepping lands exactly on each
04        forward, step back, speed 0.25x to                   event
          4x, and a scrubber with event
          markers
AN-       Click or keyboard-select a dot to        Must        Works with mouse, touch and
05        open the transaction detail panel                    keyboard
AN-       Above 200 payments on screen,            Must        Animation holds 60 frames per
06        merge dots into flowing bands with                   second on the reference laptop
          counts, so the view stays readable
          and smooth
AN-       Every colour change also shows an        Must        The view passes a colour-
07        icon and a text label                                blindness simulation check
AN-       When the user's system asks for          Must        No moving elements with reduced
08        reduced motion, replace                              motion on
          movement with a step list showing
          each station, its time and its state
ID      Requirement                          Priority   Acceptance criteria
AN-     Hide customer names and account      Must       No unmasked personal data
09      numbers on the animation; show                  appears in the animated view
```

the masked payment ID and amount only

```text
AN-     Mark slow stations using             Should     Changing a threshold updates
10      thresholds set by the bank                      highlighting within one refresh
```

(defaults: phone 2 s, gateway 300 ms, bank 1 s, iBURAQ 5 s, merchant bank 3 s)

### Face recognition and fraud

The Face recognition module shows every face check behind every payment, and the Fraud centre turns suspicious checks and payments into alerts and cases. Analysts judge each case from scores, check results and device evidence; no face image exists to show (Figure 4).

_Figure 4. Fraud centre mockup with the face fraud queue._

### What a face check record shows

```text
Field                 Values                                Notes
Face check ID and     ID, timestamp to the millisecond      Links to the payment
```

time

```text
Result                Passed, Step-up, Failed, Blocked      Final decision of the check
Match score           0.00 to 1.00                          Similarity to the enrolled
                                                            template on the phone
Liveness score        0.00 to 1.00                          Combined live-person
                                                            confidence
rPPG pulse            Detected or not detected, signal      Pulse found in the skin colour
                      quality 0 to 100                      signal
Deepfake and          0.00 to 1.00                          Higher means more likely fake
```

replay score

```text
Camera integrity      Real camera, virtual camera,          Injection attack check
                      unknown
Device attestation    Passed, failed, not available         Play Integrity or App Attest
                                                            result
Device                Model, OS version, SDK version,       Device risk signals
                      rooted or jailbroken flag
Check duration        Milliseconds per step                 Capture, geometry, rPPG,
                                                            deepfake, match, signing
```

### Face fraud attempt types

```text
Code     Attempt                                         Detected by
FF-01    Printed photo held to the camera                No pulse, texture and depth checks
FF-      Phone or screen replay                          No pulse, screen artefact detection
```

02

```text
FF-03    Mask (silicone, paper or 3D-printed)            No pulse, depth on 3D-sensor
                                                         phones
FF-      Deepfake or synthetic video                     Deepfake detector
```

04

```text
Code       Attempt                                            Detected by
FF-05      Virtual camera or video injection                  Camera integrity check
FF-06      Rooted, jailbroken or emulated device              Device attestation
FF-07      Impostor: a different person on the                Match score below threshold
           customer's phone
FF-08      Repeated failed checks in a short time             Velocity rule
FF-09      New device plus high-value payment plus            Account takeover pattern in the risk
           new payee                                          model
```

### Fraud score bands

The FacePal risk model scores every payment from 0 to 100. Bands and default actions are configurable per bank within FacePal's limits:

```text
Band          Score      Default action                                Alert
Low           0 to 39    Approve                                       None
Medium        40 to 69   Ask for a second factor                       None unless the second
                                                                       factor fails
High          70 to 89   Hold for analyst review, maximum 15           Priority 2
                         minutes, then decline
Critical      90 to      Decline and block the device for 24           Priority 1
              100        hours
```

Each score shows the model version and its top five reasons with their contribution, for example "New device: +22" or "Payee first seen today: +15".

### Face recognition requirements (FC)

```text
ID         Requirement                             Priority    Acceptance criteria
FC-        List all face checks with the fields    Must        Filters combine and return in
01         above, filterable by result, score                  under 2 seconds
           ranges, device, SDK version and
           period
ID    Requirement                             Priority   Acceptance criteria
FC-   Face check detail with a step           Must       Every failed check names the
02    timeline and each check's pass or                  failing step
```

fail reason

```text
FC-   Face fraud queue: checks classified     Must       Each attempt appears within 5
03    as FF-01 to FF-09, newest first, with              seconds of the check
```

counts per type

```text
FC-   Statistics: pass rate, step-up rate,    Must       Rates match the face recognition
04    failure rate by cause, face fraud                  report
```

attempts by type, by device model and by SDK version

```text
FC-   Never display or request face           Must       Security test finds no image
05    images, video or templates; show a                 endpoint or field
```

privacy notice on the module

```text
FC-   Mark a face check as "Genuine           Should     The label is sent to the gateway
06    customer" or "Confirmed fraud" to                  and logged
```

feed model training

### Fraud centre requirements (FD)

```text
ID    Requirement                             Priority   Acceptance criteria
FD-   Alert queue with priority, age,         Must       Unassigned priority 1 alerts flash
01    service-level countdown, assignee                  and escalate per service level
```

and status (New, In review, Escalated, Closed as fraud, Closed as genuine)

```text
FD-   Fraud score panel on every              Must       Hidden for roles without the
02    payment for permitted roles: score,                permission, including in exports
```

band, model version, top five reasons

```text
FD-   Hold queue: payments held in the        Must       A held payment auto-declines at 15
03    High band with Approve and                         minutes and logs the reason
```

Decline buttons and the time left

```text
FD-   Cases: group related payments,          Must       A case can hold up to 500
04    customers, devices and merchants;                  payments
```

timeline, notes, evidence files, tasks

```text
ID      Requirement                              Priority   Acceptance criteria
FD-     Case actions: block customer or          Must       Actions follow the maker-checker
05      device, request recall, suspend                     rules
```

merchant, refer to compliance

```text
FD-     Case closure with reason codes;          Must       A closed case can be reopened
06      closing as fraud needs fraud                        only by FRM
```

manager or compliance approval

```text
FD-     Watchlists for devices, FPIDs,           Should     A watchlisted device raises an
07      accounts and merchants, with                        alert on next use
```

expiry dates

```text
FD-     View rules and thresholds; propose       Should     A proposed change has no effect
08      a change with justification; FRM                    until approved
```

approves; FacePal confirms changes to model-level settings

```text
FD-     Fraud statistics: alerts by type, true   Must       Figures match the fraud reports
09      and false positive rates, value
```

saved, time to close

```text
FD-     Refer a case to compliance, which        Must       The draft contains all case
10      pre-fills a suspicious transaction                  payments and parties
```

report draft

## Problem resolution

Every payment that does not end cleanly becomes an exception in the Exceptions module, with a type, an owner, a service level and a set of allowed fixes. Any fix that can move money needs a second person to approve it, and every fix goes through the bank's payment orchestrator.

### Exception types and allowed fixes

```text
 Code     Exception              Raised when                       Allowed fixes
 EX-01    Status unknown         No pacs.002 from iBURAQ           Automatic pacs.028
                                 within 10 seconds                 inquiries at 10, 30 and 60
                                                                   seconds; then manual
                                                                   inquiry; escalate
Code    Exception          Raised when                    Allowed fixes
EX-     Technical reject   iBURAQ or the bank returns     Retry once with the same
02                         a technical error code         approval within 30 minutes;
                                                          otherwise ask the customer
                                                          to pay again
EX-     Business reject    Insufficient funds, limit      No retry; notify customer
03                         exceeded, account closed or    and merchant; close
                           blocked
EX-     Debited, not       Customer debited but no        Status inquiry; reconciliation
04      credited           merchant credit confirmed      check; escalate to iBURAQ
                                                          operations
EX-     Merchant not       Merchant credited but the      Resend webhook; mark
05      notified           signed webhook failed          merchant notified
EX-     Suspected          Same customer, merchant        Confirm with customer;
06      duplicate          and amount within 2 minutes    recall or refund one payment
EX-     Reconciliation     Payment missing from, or       Match manually with reason;
07      break              different in, the iBURAQ       escalate to PMA operations
                           reconciliation file
EX-     Customer dispute   Customer reports an            Open case; recall within 3
08                         unauthorised payment or        days with merchant
                           goods not received             agreement; otherwise
                                                          refund through the
                                                          merchant
EX-     Fee mismatch       FacePal fee differs from the   Adjust fee record with
09                         bank's fee plan                approval
EX-10   Connector or       Bank connector or gateway      Automatic retry with the
        gateway error      timeout or error               same idempotency key; then
                                                          manual retry
```

_Figure 5. Life of an exception, from open to closed._

### Approval (maker-checker) rules

```text
Action                      Maker            Checker                      Approval
                                                                          expires
Send status inquiry         OPS, SUP,        None                         Not
(pacs.028)                  FRA, FRM                                      applicable
Resend merchant             OPS, SUP         None                         Not
webhook                                                                   applicable
Retry technical reject      OPS              SUP                          30 minutes
Request recall (camt.056)   OPS, FRA         SUP or FRM                   24 hours
Request refund              OPS, FRA         SUP or FRM                   24 hours
Match reconciliation        OPS              SUP                          24 hours
```

break manually

```text
Adjust fee record           OPS              SUP                          24 hours
Close exception as          SUP              Head of operations (SUP      24 hours
"Written off"                                with elevated flag)
```

A request that is not approved in time expires and returns to the maker. The checker sees the full payment, the reason and the evidence before deciding, and can approve, reject or send it back with a comment.

### Resolution requirements (RS)

```text
ID      Requirement                            Priority   Acceptance criteria
RS-     Raise exceptions automatically         Must       Each EX type is raised within 60
01      from gateway events and                           seconds of its trigger
```

reconciliation results

```text
RS-     Resolution queue with type, age,       Must       Breached items turn red and
02      amount, owner, service-level                      escalate
```

countdown and status

```text
RS-     Show only the fixes allowed for the    Must       No disallowed button is visible
03      exception type and the user's role
RS-     Send every money-moving fix to         Must       Sending the same action twice
04      the bank's orchestrator through                   creates one effect
```

the gateway, using an idempotency key

```text
RS-     Approvals inbox for checkers, with     Should     Bulk approval logs each item
05      bulk approve for up to 50 items of                separately
```

the same type

```text
RS-     Recall workflow: send camt.056,        Must       Recall is refused after the window,
06      track the answer (camt.029), show                 with a refund suggested instead
```

days left in the 3-day recall window

```text
RS-     Refund workflow: create a refund       Must       Refund appears as a linked
07      through the FacePal refund API and                payment with its own journey
```

link it to the original payment

```text
RS-     Every fix records before and after     Must       Fix without a reason code cannot
08      status, reason code and free-text                 be saved
```

note

```text
RS-     Notify the customer through the        Should     Both notifications are logged
09      bank app and the merchant
```

through webhook when a fix changes the outcome

## Report catalogue

The dashboard ships with 32 reports in seven groups. Every report can run on demand or on a schedule, in Arabic or English, as PDF, Excel or CSV, and is masked according to the requester's role.

```text
ID    Report                 What it shows                Main       Default
                                                          audience   frequency
RP-   Daily payments         Count, value, success        OPS, EXE   Daily 07:00
01    summary                rate, fees, by channel and
                             funding source
RP-   Hourly volume and      Payments per hour, peak      OPS, ENG   Daily
02    peak load              minute, capacity used
RP-   Success and failure    Rejects by reason code       OPS        Daily, weekly
03    analysis               and station
RP-   Time-to-credit         p50 and p95 time per         OPS, ENG   Daily
04    performance            station and end to end
                             against the 10-second
                             iBURAQ rule
RP-   Exceptions ageing      Open exceptions by type      OPS, SUP   Daily
05                           and age band
RP-   Exception resolution   Resolved within and          SUP        Weekly
06    performance            outside service level, by
                             team member
RP-   Channel and funding    Online versus in-store,      EXE        Monthly
07    mix                    account versus card
                             token versus wallet
RP-   Merchant activity      Volume, value, refunds       OPS, EXE   Monthly
08                           and disputes per
                             merchant
RP-   Face check             Pass, step-up and failure    FRA, ENG   Daily
09    performance            rates; failures by step
RP-   Face fraud attempts    Attempts by type FF-01       FRA, FRM   Daily, weekly
10                           to FF-09, device model
                             and time
RP-   Device and SDK         Checks and failures by       ENG, FRA   Weekly
11    health                 device model, OS and
                             SDK version
RP-   Enrolment and re-      New enrolments, re-          OPS, EXE   Weekly
12    enrolment              enrolments, iDplus link
                             status
ID    Report                What it shows               Main        Default
                                                        audience    frequency
RP-   Score distributions   Match, liveness, deepfake   FRM         Monthly
13                          and fraud score
                            distributions over time
RP-   Fraud alerts          Alerts by priority, type,   FRA, FRM    Daily
14    summary               status and age
RP-   Fraud case register   All cases with status,      FRM, CMP,   Weekly
15                          value, parties and          AUD
                            outcome
RP-   Fraud losses and      Confirmed fraud losses,     FRM, EXE    Monthly
16    value saved           blocked value, recoveries
RP-   False positive        Genuine customers           FRM         Monthly
17    analysis              blocked or stepped up, by
                            rule
RP-   Watchlist report      Watchlisted customers,      FRA, FRM    Weekly
18                          devices, accounts and
                            merchants with hits
RP-   Merchant risk         Merchants by risk level,    FRM, CMP    Monthly
19                          refund and dispute rates
RP-   Rule and threshold    Every proposed and          FRM, AUD    On demand
20    change log            approved change with
                            approver
RP-   Settlement and        Ledger versus iBURAQ        OPS,        Daily 06:00
21    reconciliation        reconciliation file,        finance
                            matched and unmatched
RP-   Reconciliation        Unmatched items with        OPS, SUP    Daily
22    breaks                age and owner
RP-   FacePal fee           Fees per payment and        Finance     Monthly
23    statement             per merchant for the
                            billing period
RP-   Bank revenue share    Bank's share of FacePal     Finance,    Monthly
24    statement             fees                        EXE
RP-   Recalls and refunds   Requests, approvals,        OPS, CMP    Weekly
25                          outcomes and amounts
                            returned
 ID    Report                  What it shows                  Main           Default
                                                              audience       frequency
 RP-   Suspicious              Case data in the format        CMP            On demand
 26    transaction report      required by the Financial
       draft                   Follow-Up Unit, for
                               compliance to review and
                               file
 RP-   PMA activity return     FacePal volume and value       CMP            Monthly, or as
 27                            over iBURAQ by type, in                       the PMA
                               the PMA's template                            requires
 RP-   Limits and caps         Payments checked               CMP, AUD       Monthly
 28    compliance              against iBURAQ caps and
                               bank limits, with any
                               breaches
 RP-   Complaints and          Customer complaints and        CMP, EXE       Monthly
 29    disputes                disputes with outcome
                               and time to close
 RP-   Integration health      Uptime, incidents and          ENG, AUD       Weekly
 30                            latency for PMA services,
                               gateway, connector and
                               SDK
 RP-   User access review      Users, roles, last login,      ADM, AUD       Quarterly
 31                            permission changes,
                               dormant accounts
 RP-   Audit log extract       Filtered audit entries         AUD, CMP       On demand
 32                            with before and after
                               values
```

Report requirements:

```text
ID     Requirement                            Priority    Acceptance criteria
RP-    Run any permitted report with          Must        Reports up to 1 million rows finish
F1     parameters: period, merchant,                      within 5 minutes
```

channel, status, branch

```text
RP-    Schedule reports with recipients,      Must        Scheduled runs deliver within 10
F2     format and delivery by email, SFTP                 minutes of the set time
```

or in-app

```text
ID      Requirement                           Priority   Acceptance criteria
RP-     Apply role masking and watermark      Must       Watermark present on every page
F3      each file with the requester's name              or sheet
```

and time

```text
RP-     Sign regulatory reports (RP-26 to     Must       The stored hash matches the
F4      RP-28) with a hash and keep an                   delivered file
```

immutable copy

```text
RP-     Keep report run history and files     Must       Older files are removed
F5      for 13 months; regulatory reports                automatically, regulatory files are
        for 10 years                                     kept
RP-     Report builder: choose fields,        Could      Custom reports obey the same
F6      filters and grouping to save a                   masking rules
```

custom report

The exact PMA templates for RP-27 and the Financial Follow-Up Unit format for RP-26 must be confirmed with the bank's compliance team before build.

### Integration settings and status

The Integrations module holds every setting that connects FacePal to the PMA, the bank's mobile app and the FacePal Gateway, and a status page that shows whether each connection is healthy right now (Figure 6). Secrets are never shown or stored in the dashboard: it holds references to keys kept in the bank's HSM or vault. Every settings change needs approval and is logged with before and after values.

_Figure 6. Integration status page mockup._

### PMA services

```text
Service          What FacePal uses   Settings held               Status signals shown
                 it for
iBURAQ           Send and track      Participant ID, bank BIC,   State, last pacs.002
instant          payments through    connector endpoint          received, p95 time to
payments         the bank's          reference, message          credit, reject rate,
                 participant         timeouts, inquiry           unknown-status count,
                 connection          schedule, transaction       certificate expiry
                                     caps in force
iBURAQ           Daily matching at   File source (SFTP path      File received or missing,
reconciliation   00:00               reference), expected        time received, records,
file                                 arrival time, parser        matched, unmatched
                                     version
                 The bank's          Liquidity threshold for     Settlement window open
```

.

```text
                 liquidity behind    FacePal alerts, contact     or closed, iBURAQ
..               iBURAQ              list for top-ups            settlement balance
Buraq RTGS                                                       against threshold (if the
                                                                 bank shares it), last top-
                                                                 up
Service          What FacePal uses      Settings held                 Status signals shown
                 it for
iDplus digital   Link FacePal           iDplus API endpoint           State, verification
financial        enrolment to the       reference, client ID          success rate, p95
identity         customer's             reference, assurance          response time, last error
                 verified identity      level required
Financial        Filing of              Filing method used by         Last report filed
Follow-Up        suspicious             the bank, responsible         (recorded manually by
Unit channel     transaction            officer                       compliance)
                 reports by
                 compliance
```

Each PMA service shows one of four states: Operational (green), Degraded (amber: slow or error rate above threshold), Down (red: no successful message within the check window), or Maintenance (grey: planned window entered by ENG). A change to Degraded or Down raises an alert to ENG and OPS and appears on every user's health strip.

### Bank mobile app SDK

```text
Setting                              Options                                    Who approves
App identity                         Android package name and signing           ENG with
                                     certificate hash; iOS bundle ID and        FacePal
                                     team ID
SDK key reference                    Per app and per environment; rotate        ENG
                                     on demand
Minimum and recommended              Older versions are blocked or asked to     ENG
SDK version                          update
Match threshold                      Within FacePal's allowed range; default    FRM
                                     set by FacePal
Liveness and deepfake                Within FacePal's allowed range             FRM
```

thresholds

```text
rPPG pulse required                  Always, or above an amount set by the      FRM
                                     bank
Step-up method                       Bank PIN, bank OTP, or second face         FRM
                                     check
Device policy                        Block rooted or jailbroken devices,        FRM
                                     require attestation, block emulators
Setting                           Options                                    Who approves
Fallback                          Allow the bank's standard                  FRM
                                  confirmation when the face check
                                  cannot run
Push and deep links               Push service references (FCM, APNs),       ENG
                                  deep-link scheme for payment
                                  requests
Capture screen branding           Bank logo, colours, Arabic and English     ENG
                                  wording
Rollout                           Percentage of customers enabled, by        ENG with FRM
                                  segment; kill switch
```

Status signals for the mobile SDK: active devices by SDK version, face check error rate, median check time, crash-free sessions as reported by the SDK, and share of devices failing attestation.

### FacePal Gateway

```text
Setting                    Options
Environment                Sandbox, pre-production, production
Bank tenant ID             Issued by FacePal
Client credentials         OAuth 2.0 client ID and secret reference; rotate every 90 days
```

reference

```text
Mutual TLS                 Client certificate reference, expiry, renewal reminder 30 days
                           ahead
Webhook endpoints          Bank connector URL, signing secret reference, event
                           subscriptions, retry policy
Event stream               Subscribed event types, consumer group, replay window
IP allowlist               Bank egress IP ranges
Rate limits                Read and action limits per minute for the dashboard
```

### Integration requirements (IN)

```text
ID     Requirement                           Priority   Acceptance criteria
IN-    Show each PMA service, the            Must       Status updates at least every 30
01     gateway, the bank connector and                  seconds
```

the mobile SDK on one status page with state, last success, latency and error rate

```text
IN-    Run health checks: heartbeat for      Must       A stopped service turns red within
02     gateway and connector, synthetic                 60 seconds
```

iDplus call every 5 minutes, message-flow checks for iBURAQ

```text
IN-    Record incidents automatically        Must       Incident duration matches the
03     with start, end, duration and                    status history
```

affected payments

```text
IN-    Edit settings through a form with     Must       An unapproved change is not
04     validation, a test-connection                    applied
```

button, and approval before go-live

```text
IN-    Keep version history of every         Must       Rollback restores the previous
05     setting with rollback                            value and logs it
IN-    Never display secret values; show     Must       Security test finds no secret in
06     reference, owner and expiry only                 pages, logs or exports
IN-    Warn 30, 14 and 7 days before any     Must       Warnings reach ENG by email and
07     certificate or key expires                       in-app
IN-    Planned maintenance windows per       Should     No alert is raised inside a declared
08     service, suppressing alerts during               window
```

the window

```text
IN-    Push SDK settings to the bank app     Must       95% of active devices receive
09     through the gateway; show which                  changes within 1 hour
```

devices have the new settings

### FacePal Gateway integration contract

The dashboard reads from and acts through the FacePal Gateway API v1, and receives live updates from the gateway's event stream (Figure 7). Its own back end (a backend-for- frontend service) holds the gateway credentials, enforces roles and maker-checker, and

passes the acting user to the gateway on every call. The browser never talks to the gateway directly.

_Figure 7. How the dashboard connects to the gateway, the bank and the PMA._

### Conventions

```text
Topic              Rule
Base URL           https://gateway.facepal.example/v1 (placeholder
                   for the production domain)
Authentication     OAuth 2.0 client credentials over mutual TLS;
                   access tokens live 10 minutes
Tenant scope       Every token is bound to one bank tenant; the
                   gateway rejects cross-tenant IDs
Acting user        Header X-FacePal-Actor with the signed user ID
                   and role; money-moving calls also carry X-FacePal-
                   Checker
Idempotency        Every POST, PUT and PATCH carries an
                   Idempotency-Key; repeats within 24 hours return
                   the first result
Tracing            W3C traceparent header on every call and event
Time               ISO 8601 in UTC; the dashboard converts to the
                   bank's time zone
Topic             Rule
Money             Amount as a decimal string with an ISO 4217
                  currency code, for example "120.00" and "ILS"
Paging            Cursor based: limit (maximum 500) and
                  next_cursor
Errors            RFC 9457 problem details
                  (application/problem+json) with a FacePal error
                  code
Rate limits       600 reads and 60 actions per minute per tenant by
                  default; 429 with Retry-After
Versioning        Breaking changes only in a new major version; v1
                  supported for at least 18 months after v2
```

### API endpoints

```text
 Method and path                            Purpose                        Used by module
 GET /stats                                 Aggregated figures and         Overview, Live
                                            time series for a period and   monitor
                                            grouping
 GET /payments                              Search payments with           Transactions
                                            filters and cursor
 GET /payments/{id}                         Payment detail                 Transactions
 GET /payments/{id}/journey                 Ordered events with            Transactions, Live
                                            timestamps for the             monitor
                                            animation
 GET /payments/{id}/messages                ISO 20022 messages,            Transactions
                                            formatted and raw
 GET /payments/{id}/evidence                Signature, device key and      Transactions
                                            attestation evidence
 POST /payments/{id}/inquiries              Send a pacs.028 status         Exceptions
                                            inquiry
 POST /payments/{id}/retries                Retry a technical reject       Exceptions
                                            with the original approval
Method and path                        Purpose                       Used by module
POST /payments/{id}/recalls            Request a recall (camt.056)   Exceptions, Fraud
                                                                     centre
GET /recalls/{id}                      Recall status and answer      Exceptions
                                       (camt.029)
POST /refunds                          Create a refund linked to a   Exceptions
                                       payment
POST /payments/{id}/merchant-          Resend the merchant           Exceptions
notifications                          webhook
GET /exceptions and PATCH              List exceptions; update       Exceptions
/exceptions/{id}                       owner, status, reason
GET /face-checks and GET /face-        Face check list and detail    Face recognition
checks/{id}                            (scores only)
POST /face-checks/{id}/labels          Label a check as genuine      Face recognition
                                       or confirmed fraud
GET /payments/{id}/risk                Fraud score, band, model      Fraud centre
                                       version and reasons
GET /fraud/alerts and PATCH            Alert queue and updates       Fraud centre
```

/fraud/alerts/{id}

```text
POST /fraud/holds/{id}/decision        Approve or decline a held     Fraud centre
                                       payment
POST /fraud/cases, GET and PATCH       Create and manage cases       Fraud centre
```

/fraud/cases/{id}

```text
GET and PUT /fraud/watchlists          Read and change               Fraud centre
                                       watchlists
GET /fraud/rules and POST              Read rules; propose           Fraud centre
/fraud/rules/proposals                 threshold changes
GET /customers/{fpid}                  FacePal profile, devices,     Customers
                                       links, limits
POST /customers/{fpid}/blocks and      Block and unblock             Customers, Fraud
DELETE                                 customer or device            centre
```

/customers/{fpid}/blocks/{blockId}

```text
PATCH /customers/{fpid}/limits         Change limits                 Customers
POST /customers/{fpid}/re-enrolments   Force re-enrolment            Customers
 Method and path                            Purpose                        Used by module
 GET /merchants, GET /merchants/{id}        Merchant list and detail       Merchants
 POST /merchants/{id}/suspensions and       Suspend and reinstate          Merchants
```

DELETE .../{suspensionId}

```text
GET /reconciliation/runs and GET           Daily reconciliation results   Exceptions,
/reconciliation/breaks                     and breaks                     Reports
GET /integrations/status                   Live status of PMA             Integrations
                                           services, connector, SDK
GET and PUT                                PMA and gateway settings       Integrations
/integrations/{service}/settings           (references only)
GET and PUT /sdk/settings, GET             Mobile SDK settings and        Integrations
/sdk/devices                               device rollout
GET /events/stream                         Server-sent events stream      Live monitor,
                                           with replay from a cursor      Notifications
```

### Events

The gateway publishes these events on the stream and, if subscribed, as signed webhooks to the bank connector. Each webhook carries the header FacePal-Signature with a timestamp and an HMAC-SHA256 of the body; the receiver rejects signatures older than 5 minutes.

```text
Event                                            Raised when
payment.created                                  A merchant creates a FacePal payment
                                                 request
face_check.started, face_check.completed         The phone starts and finishes the face
                                                 check
approval.signed                                  The phone returns a signed approval
risk.scored                                      The gateway scores the payment
payment.held, payment.hold_decided               A High-band payment is held and then
                                                 decided
payment.submitted_to_bank, bank.accepted,        The bank receives, accepts or rejects the
bank.rejected                                    payment
Event                                            Raised when
iburaq.sent, iburaq.accepted, iburaq.rejected,   iBURAQ message outcomes
```

iburaq.status_unknown

```text
merchant.credited, merchant.notified             Merchant credit and notification
payment.final                                    Reconciled and fee billed
payment.blocked                                  Stopped by face check or fraud rule
exception.raised, exception.updated              Exception lifecycle
recall.requested, recall.answered,               Recall and refund lifecycle
```

refund.created

```text
fraud.alert_raised, fraud.case_updated           Fraud workflow
integration.status_changed                       A service changes state
sdk.settings_applied                             A device confirms new SDK settings
```

Example event:

{ "id": "evt_01JF8Q2M7Y3N", "type": "iburaq.accepted", "occurred_at": "2026-12-09T08:14:03.412Z", "tenant_id": "bank_ps_001", "payment_id": "pay_01JF8Q2K9D4X", "end_to_end_id": "FPL20261209081401A7", "station": "iburaq", "duration_ms": 1830, "amount": "120.00", "currency": "ILS", "status": "accepted", "iso_message": { "type": "pacs.002", "status_code": "ACSC" }, "trace": "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01" }

Example action call, recall with maker and checker:

POST /v1/payments/pay_01JF8Q2K9D4X/recalls Authorization: Bearer <token> Idempotency-Key: 7d1c2f0e-6a3b-4b8e-9f21-1a2b3c4d5e6f X-FacePal-Actor: <signed: user=u_1042, role=OPS> X-FacePal-Checker: <signed: user=u_2077, role=SUP> Content-Type: application/json

{ "reason_code": "FRAD", "note": "Customer reports unauthorised payment, case CS-2291" }

## Data requirements

The dashboard keeps 13 months of searchable data and archives the rest under the bank's record-keeping policy. It stores no face images, templates, card numbers or secrets. Default retention periods below must be confirmed by the bank's compliance team against its AML and record-keeping obligations.

```text
 Entity           Key fields                Source           Searchable   Archive
 Payment          Payment ID, end-to-       Gateway          13 months    10 years
                  end ID, iBURAQ
                  reference, amount,
                  currency, fee,
                  channel, funding
                  source type,
                  customer FPID,
                  masked account,
                  merchant ID, status,
                  timestamps
 Journey event    Event ID, type,           Gateway          13 months    10 years
                  station, occurred at,
                  duration, result, trace
                  ID
 ISO 20022        Message type,             Bank connector   13 months    10 years
 message          direction, timestamp,     via gateway
                  status code, raw XML
Entity            Key fields                  Source          Searchable   Archive
Face check        Check ID, payment ID,       Gateway         13 months    5 years
                  device ID, result,
                  match, liveness,
                  rPPG, deepfake
                  scores, camera
                  integrity, attestation,
                  step durations, SDK
                  version
Risk score        Payment ID, score,          Gateway         13 months    10 years
                  band, model version,
                  top five reasons
Fraud alert       Alert ID, type, priority,   Dashboard and   13 months    10 years
                  status, assignee,           gateway
                  timestamps, linked
                  items
Fraud case        Case ID, status, linked     Dashboard       13 months    10 years
                  payments and
                  parties, notes,
                  evidence files,
                  closure reason,
                  approver
Exception         Exception ID, type,         Dashboard and   13 months    10 years
                  payment ID, owner,          gateway
                  status, service-level
                  due time, fixes
                  applied
Action            Action ID, type,            Dashboard       13 months    10 years
                  maker, checker,
                  request and decision
                  times, reason code,
                  result, idempotency
                  key
Customer          FPID, enrolment date,       Gateway         While        10 years after
FacePal profile   iDplus link status,                         active       closure
                  limits, block status,
                  consent date
 Entity           Key fields                Source          Searchable   Archive
 Device           Device ID, model, OS,     Gateway         While        5 years
                  SDK version, key ID,                      active
                  attestation history,
                  status
 Merchant         Merchant ID, name,        Gateway         While        10 years after
                  account (masked),                         active       closure
                  category, fee plan,
                  risk level, status
 Report run       Report ID,                Dashboard       13 months    10 years for
                  parameters,                                            regulatory
                  requester, time, file                                  reports
                  hash, recipients
 Integration      Service, setting, value   Dashboard       All          10 years
 setting          or secret reference,                      versions
                  version, changed by,
                  approved by
 Service status   Service, state, start,    Dashboard       13 months    5 years
 and incident     end, affected
                  payments
 User and role    User ID, name, email,     Bank identity   While        10 years
                  roles, status, last       provider and    active
                  login, approvals          dashboard
 Audit event      Time, user, role, IP,     Dashboard       13 months    10 years, write-
                  action, object, before                                 once
                  and after values
```

Data quality rules: every payment must have a complete journey or an open exception; every money-moving action must have both a maker and a checker; and every amount must reconcile to the iBURAQ file or appear as a break.

## Business rules and service levels

These rules are the defaults each bank starts with. Banks can tighten them; loosening any rule marked "fixed" requires FacePal's agreement.

```text
ID      Rule                                Default                    Changeable by
BR-     A payment with no pacs.002          10 s, fixed by iBURAQ      Fixed
01      after 10 seconds becomes            rules
```

"Status unknown"

```text
BR-     Automatic status inquiries for      At 10, 30 and 60 seconds   ENG with SUP
02      unknown payments                                               approval
BR-     Retry of a technical reject uses    30 minutes, once           Fixed
03      the original approval only within
BR-     Any change to amount or payee       Always                     Fixed
04      needs a new customer approval
BR-     Recall requests allowed within      3 days of the payment,     Fixed
05                                          per iBURAQ rules
BR-     Held High-band payments auto-       15 minutes                 FRM, between 5 and
06      decline after                                                  30 minutes
BR-     Critical-band payment blocks        24 hours                   FRM, between 1 and
07      the device for                                                 72 hours
BR-     Face check failures before the      3 in 10 minutes, locked    FRM
08      FacePal method is locked for        for 30 minutes
```

the customer

```text
BR-     Maker and checker must be           Always                     Fixed
09      different people
BR-     Unmasked data views per user        200 in one day             ADM
10      before a supervisor is alerted
BR-     Exports above 10,000 rows           10,000 rows                ADM
11      need SUP or FRM approval
BR-     Reconciliation must finish by       06:00 each day             ENG
```

12

```text
BR-     Business days and holidays          Bank calendar              ADM
```

13

Service levels for work in the dashboard:

```text
Item                      Acknowledge within         Resolve within        Escalate to
Priority 1 fraud alert    5 minutes, 24/7            1 hour                FRM, then head of
                                                                           risk
Priority 2 fraud alert    15 minutes in              4 hours               FRM
                          working hours
Held payment (High        Immediately                15 minutes            FRM
```

band)

```text
Status unknown (EX-       5 minutes                  1 hour                SUP, then iBURAQ
01)                                                                        operations
Debited, not credited     15 minutes                 4 hours               SUP
```

(EX-04)

```text
Reconciliation break      1 hour in working          End of next           SUP, then finance
(EX-07)                   hours                      business day
Customer dispute          4 working hours            3 business days       SUP and FRM
```

(EX-08)

```text
PMA service Down          5 minutes, 24/7            Per bank incident     ENG on call, then
                                                     process               CIO
Certificate expiring in   1 business day             Before expiry         ENG lead
```

7 days

## Non-functional requirements

```text
ID       Area             Requirement                    Target
NF-      Performance      Page load for any screen       Under 2 s (p95) on a 20 Mbps
01                                                       connection
NF-      Performance      Live event display delay       Under 2 s (p95) from gateway event
```

02

```text
NF-      Performance      Search over 13 months          Under 2 s (p95)
```

03

```text
NF-      Performance      Animation frame rate           60 fps with up to 200 dots; smooth
04                                                       bands above that
NF-      Capacity         Concurrent users per           200, with no slowdown
05                        bank
ID      Area            Requirement               Target
NF-     Capacity        Event throughput per      2,000 events per second sustained
06                      bank
NF-     Availability    Dashboard availability    99.9% monthly; live monitor 99.95%
```

07

```text
NF-     Resilience      Recovery after a region   RTO under 30 minutes, RPO under 1
08                      failure                   minute
NF-     Security        Authentication            Bank SSO with multi-factor login; no
09                                                shared accounts
NF-     Security        Transport and storage     TLS 1.3; data encrypted at rest with
10                                                bank-controlled keys
NF-11   Security        Application security      OWASP ASVS level 2; annual
                                                  penetration test; no high findings
                                                  open at go-live
NF-     Security        Browser hardening         Content Security Policy, no third-
12                                                party scripts, secure and HttpOnly
                                                  cookies
NF-     Privacy         Biometric data            No face images, video or templates
13                                                received, stored or displayed
NF-     Privacy         Personal data             Masked by default; unmasking
14                                                logged; data residency per PMA rules
                                                  and bank policy
NF-     Audit           Integrity                 Audit log write-once, hash-chained,
15                                                forwarded to the bank SIEM
NF-     Accessibility   Standard                  WCAG 2.2 AA; full keyboard use;
16                                                screen reader labels
NF-     Language        Arabic and English        All screens, reports, emails; right-to-
17                                                left in Arabic; Arabic-Indic or Latin
                                                  digits by user choice
NF-     Time            Time zone                 Asia/Hebron by default; daylight
18                                                saving handled; all stored times in
                                                  UTC
NF-     Browsers        Support                   Latest two versions of Chrome, Edge,
19                                                Firefox and Safari; minimum screen
                                                  width 1280 px; tablet view read-only
 ID         Area            Requirement                       Target
 NF-        Observability   Monitoring of the                 Metrics, logs and traces with
 20                         dashboard itself                  OpenTelemetry; alerts to ENG
 NF-        Branding        Look                              FacePal design system with the
 21                                                           bank's logo; FacePal blue for primary
                                                              actions
 NF-        Deployment      Hosting                           Per-bank tenant; cloud region or bank
 22                                                           data centre agreed per bank
```

## Delivery plan, acceptance and risks

The dashboard ships in three releases, each tied to the requirement priorities. Durations are set in the project plan once the pilot bank is confirmed.

```text
Release               Contents                                  Exit criteria
R1 Pilot              All Must requirements: overview,          UAT signed by the pilot bank;
                      live monitor, transactions with           penetration test with no high
                      journey animation, face checks            findings; 2 weeks of parallel run
                      and face fraud queue, fraud alerts        with no unexplained reconciliation
                      and holds, exceptions with inquiry,       break
                      retry, recall and refund, PMA and
                      integration status, roles, SSO,
                      audit, and reports RP-01, 03, 04,
                      05, 09, 10, 14, 21, 22, 26, 31, 32
R2 General            All Should requirements: full case        Second bank live; service levels
release               management, watchlists, rule              met for 30 days
                      proposals, merchants, customer
                      limits, report scheduling and all 32
                      reports, SDK settings push, multi-
                      channel notifications,
                      maintenance windows
R3                    Could requirements: wallboard,            Agreed per bank
Enhancements          custom report builder, further
                      analytics
```

### Acceptance testing

```text
Test                                Who runs it               Passes when
Functional test of every            FacePal QA, then          Every Must requirement passes
requirement's acceptance            bank UAT team
```

criteria

```text
Role and permission test            Bank security             Each role sees and does exactly
                                                              what the matrix allows
Maker-checker test                  Bank operations           No money-moving action
                                                              completes with one person
Animation accuracy test             FacePal QA                Replayed timings equal event
                                                              timestamps for 1,000 sampled
                                                              payments
Reconciliation test                 Bank finance              14 consecutive daily files match
                                                              with all breaks explained
Privacy test                        Bank security and         No face image, template, card
                                    FacePal                   number or secret found
                                                              anywhere
Performance test                    FacePal                   NF-01 to NF-06 met at twice the
                                                              expected peak
Arabic and accessibility test       Bank digital team         Every screen correct in Arabic;
                                                              WCAG 2.2 AA audit passes
Failover test                       FacePal and bank IT       RTO and RPO met in a live drill
```

### Risks

```text
Risk                             Impact                         Mitigation
PMA report templates or          Regulatory reports or PMA      Confirm with the bank and
status feeds are not available   status incomplete              PMA before build; allow
as assumed                                                      manual status entry as
                                                                fallback
The bank does not share          Liquidity status not shown     Show it as "not shared"; keep
iBURAQ liquidity data                                           alerts based on reject codes
Risk                          Impact                       Mitigation
Too many alerts overwhelm     Real fraud missed            Tune thresholds in the pilot;
analysts                                                   track false positive rate (RP-
                                                           17)
Staff over-use unmasking      Privacy breach               Masking by default, daily
                                                           limit alert (BR-10), access
                                                           reviews
Animation slows down on       Poor live monitoring         Band mode above 200 dots;
bank laptops                                               reduced-motion fallback;
                                                           reference-laptop test
```

### Open questions

Which identity provider and multi-factor method does the pilot bank use? Will the bank share its iBURAQ settlement balance and Buraq window status with FacePal? What exact format does the PMA require for the activity return (RP-27)? What filing format does the Financial Follow-Up Unit accept for suspicious transaction reports (RP-26)? Which record-retention periods does the bank's compliance team require for each entity? Where will the dashboard be hosted: FacePal cloud region or the bank's data centre? Who are the named approvers listed in Document control?

### Glossary and sources

```text
Term                         Meaning
BFF                          Backend-for-frontend: the dashboard's own server
                             that talks to the gateway
camt.056, camt.029           ISO 20022 recall request and its answer
Exception                    A payment that did not end cleanly and needs
                             attention
FPID                         FacePal Digital ID linking a customer's payment
                             methods
Term                            Meaning
Held payment                    A High-band payment waiting for an analyst's
                                decision
iBURAQ                          The PMA's instant payment system
iDplus                          The PMA's digital financial identity
Maker-checker                   One person requests an action, a different person
                                approves it
Masking                         Hiding part of a value, such as all but the last 4
                                digits
pacs.008, pacs.002, pacs.028    ISO 20022 credit transfer, status report and status
                                inquiry
p50, p95                        The median and the value that 95% of
                                measurements fall below
rPPG                            Remote photoplethysmography: reading the pulse
                                from skin colour on camera
Station                         One of the six stages in the journey animation
Tenant                          One bank's isolated space in the dashboard
```

Sources:

PMA Instructions No. 1 of 2024 on the iBURAQ instant payment system: 10-second crediting, 24/7 operation, reconciliation file at 00:00, recall rules PMA: launch of iDplus, September 2025 RFC 9457: Problem Details for HTTP APIs W3C Trace Context WCAG 2.2 OWASP Application Security Verification Standard FacePal: Pay With a Look, solution architecture by Amjad Khaliliah
