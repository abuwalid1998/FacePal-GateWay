# FacePal solution components and end-to-end design (working edition)

_Status: working summary, maintained in the repository. Owner: solution architect._

> **Why this file exists.** The development plan's agent prompts point to numbered sections
> ("section 4.5", "component 13", "Flow G") of *FacePal solution components and end-to-end design,
> version 1.0, December 2026*. That document was not supplied with the repository's first
> commit. This file rebuilds those sections from the four source documents in this folder so every
> stage card has a target. Every statement here either quotes a source document (cited in
> brackets) or is marked **Decision** and recorded in `docs/adr/`. When the original v1.0
> document is added, reconcile it with this file and record any difference as an ADR.

Sources: [SO] `solution-overview.md` · [TS] `techstack.md` · [CJ] `customer-journey.md` ·
[BRD] `dashboard-brd.md` · [DP] `development-plan.md`.

## 1. What FacePal is

FacePal lets a customer approve a payment by looking at their phone. The bank keeps the
customer, the account and the money; FacePal proves who approved [SO]. The phone sends a
signed approval, never a picture; the FPID holds references, never card numbers; FacePal builds
on the PMA's iDplus identity [SO]. Money only moves through the bank's own orchestrator and
iBURAQ [SO, Architecture].

## 2. Components

Component numbers follow [TS, "Tech stack behind each component"].

| No. | Component | Lives in this repository at | Stage |
|----:|-----------|-----------------------------|-------|
| 01 | Bank mobile app (bank-owned) | `sdk/*/sample-bank-app` (sample only) | P |
| 02 | FacePal SDK (Android, iOS) | `sdk/android`, `sdk/ios` | P |
| 03 | FaceReader (C++ core, bindings) | `sdk/facereader-core` | R |
| 04 | Secure key store (Secure Enclave, StrongBox) | inside `sdk/*` | P |
| 05 | POS FacePal plug-in | `pos/` | Q |
| 06 | Checkout and merchant API | `web/checkout`, `services/merchant-api` | M, Q |
| 07 | Edge and API gateway | `platform/edge`, `services/cell-router` | G |
| 08 | Payment request service | `services/payment-request` | J |
| 09 | Trust engine | `services/trust-engine` | J |
| 10 | Fraud and risk engine | `services/risk-engine` | S |
| 11 | Transaction engine | `services/transaction-engine` | L |
| 12 | FPID vault (with tenants and device registry) | `services/fpid-vault` | K |
| 13 | Token service (PCI zone) | `services/token-service` | T |
| 14 | Notification service | `services/notifications` | N |
| 15 | Event backbone (Kafka) | `contracts/events`, `platform/` | C, D |
| 16 | Reconciliation and billing | `services/reconciliation` | V |
| 17 | Data and reporting | `ml/`, `services/reconciliation/dbt` | V |
| 18 | ML platform | `ml/` | S, R |
| 19 | Security services (HSM, Vault, PKI, SPIRE) | `platform/security`, `infra/` | F |
| 20 | Observability | `platform/observability` | H |
| 21 | Bank dashboard and BFF | `web/dashboard`, `services/dashboard-bff` (per bank), `services/gateway-api` (in each cell) | U |
| 22 | Agentic AI platform | later (stage Z) | Z |
| 23 | Bank connector | `connector/` | O (stub in L) |
| 24–31 | Bank, PMA and external systems | `sim/` simulators | I |

## 3. Flows

| Flow | Name | Summary |
|------|------|---------|
| A | Enrolment | Bank app → SDK face scan → hardware key → public key + attestation + liveness evidence registered through the bank to the FPID vault [CJ Part A] |
| B | In-store payment | POS creates request → NFC/QR/push link → phone verifies link, fetches details → face check → signed approval → gateway → bank → iBURAQ [CJ Part B] |
| C | Online payment | `checkout.js` creates request via merchant server → app hand-off or QR → same as B from the face check [SO, Plug and Play] |
| D | Refund | Merchant or POS refunds → bank of the merchant sends a new iBURAQ credit [CJ, After the payment] |
| E | Recall and dispute | camt.056 within 3 days, merchant's approval needed, answer camt.029 [CJ; BRD EX-08] |
| F | Device revocation | Customer or bank revokes → next approval from that key fails within 1 s [DP stage K] |
| G | Daily reconciliation | iBURAQ file at 00:00 → each bank connector → match FacePal, bank and iBURAQ records → breaks as EX-07 → fee billing [SO; BRD] |

## 4. Design of the payment path

### 4.1 Money and identifiers

- Money is a decimal string with at most two fraction digits plus an ISO 4217 code, e.g.
  `"87.50"` / `"ILS"`. No floating point anywhere [DP CLAUDE.md; BRD Conventions].
- **Decision (ADR-0005).** Identifiers are prefixed, sortable and random: `rq_` payment request,
  `pay_` payment, `dev_` device, `fp_` FPID, `evt_` event, `ex_` exception. A payment and its
  request share the same suffix so either can be derived from the other.
- The iBURAQ end-to-end ID is `FPL` + UTC timestamp + random characters [BRD example event,
  `FPL20261209081401A7`]. **Decision (ADR-0016)**: 16 random base32 characters (80 bits, 33
  characters in all), because two collided within a single second under load.

### 4.2 Tenants and cells

A bank is a tenant file in `tenants/` with its ID, connector endpoint, certificate references,
limits, SDK settings and cell [TS, Adding a bank]. The cell router sends each tenant's traffic to
its cell; a large bank can span several cells by account range [TS, How it scales]. Every row
carries a tenant ID; the gateway rejects cross-tenant IDs [TS; BRD].

### 4.3 Events

Every state change is published through the transactional outbox to Kafka, partitioned by
account, with Avro schemas in `contracts/events/` [TS]. The event names are those of the BRD
gateway contract [BRD, Events]. The ten event families are: payment, face_check, approval,
risk, bank, iburaq, merchant, exception, recall/refund, fraud (plus integration and sdk status).

### 4.4 Reconciliation and billing

iBURAQ issues the reconciliation file at 00:00 [SO; CJ]. Each bank connector forwards it.
Reconciliation matches FacePal, bank and iBURAQ records by end-to-end ID, amount and currency;
a missing or different record is a break, raised as EX-07 [BRD]. A matched payment moves to
`FINAL` and the FacePal fee (0.75%–1.0% by merchant plan) and the bank's revenue share are
calculated [SO, Business model]. Every amount must reconcile or appear as a break [BRD, Data
quality rules]. **Decision (ADR-0036)**: the transaction engine bills the fee and the payer's
bank's share in the transaction that makes the payment `FINAL`; a plan the merchant's bank lists
differently raises EX-09; statements are built from the lakehouse, across cells.
**Decision (ADR-0038)**: reconciliation publishes its runs and breaks, billing events carry the
whole bill, and Kafka Connect's Iceberg sink keeps every report topic in the lakehouse; RP-21 to
RP-24 and the merchant statement are dbt models over those events (Trino; tested on DuckDB).
**Decision (ADR-0039)**: the dashboard runs RP-21 to RP-24 through gateway-v1 `getReportData`;
gateway-api sends those four to the reconciliation service of the bank's cell, which reads the
report tables in Trino, read-only, cut to the bank.

### 4.5 Transaction engine and the payment state machine

The transaction engine runs every payment once, through an explicit state machine, to a defined
end [DP stage L]. **Decision (ADR-0006)**: the states and transitions below; the table in
`services/transaction-engine/.../state/Transitions.kt` is the single source of truth and tests are
generated from it.

| State | Meaning | Entered by | Timeout in state |
|-------|---------|-----------|------------------|
| `CREATED` | Payment request exists, waiting for the customer | merchant or POS request | 120 s → `EXPIRED` [CJ] |
| `AUTHORISED` | Signed approval verified, risk Low or Medium (after step-up) | trust engine + risk | — (immediately submitted) |
| `HELD` | Risk band High; waiting for a fraud analyst | risk | 15 min → `DECLINED` [BRD BR-06] |
| `SUBMITTED` | Verified instruction sent to the customer's bank | engine → connector | 10 s → EX-10 retry with the same idempotency key [BRD] |
| `SENT` | Bank accepted, reserved funds and sent pacs.008 | bank result | 10 s without pacs.002 → `UNKNOWN` [BRD BR-01] |
| `UNKNOWN` | No pacs.002; status inquiries pending | timeout | pacs.028 at 10, 30, 60 s after send; then EX-01 [BRD BR-02] |
| `CREDITED` | pacs.002 ACSC: merchant credited | bank result | — |
| `FINAL` | Reconciled and fee billed | reconciliation | — |
| `DECLINED` | Refused before money moved: trust failure, Critical risk, held and declined, bank business reject | various | terminal |
| `REJECTED` | pacs.002 RJCT from iBURAQ or the merchant's bank; bank releases the hold | bank result | a technical reject (EX-02) may be sent again once within 30 min (ADR-0047); otherwise terminal |
| `EXPIRED` | Customer did not approve within 120 s | timeout | terminal |
| `CANCELLED` | Merchant or cashier cancelled before approval | merchant | terminal |
| `REFUNDED` | Fully refunded after credit | refund | terminal |

Allowed transitions (everything else is forbidden and tested as such):

```text
CREATED    -> AUTHORISED | HELD | DECLINED | EXPIRED | CANCELLED
HELD       -> AUTHORISED | DECLINED
AUTHORISED -> SUBMITTED
SUBMITTED  -> SENT | DECLINED | SUBMITTED (retry, same idempotency key)
SENT       -> CREDITED | REJECTED | UNKNOWN
UNKNOWN    -> CREDITED | REJECTED | UNKNOWN (next inquiry)
CREDITED   -> FINAL | REFUNDED
FINAL      -> REFUNDED
REJECTED   -> SUBMITTED (EX-02 retry of a technical reject, once, within 30 minutes; ADR-0047)
```

Rules:

1. Every command carries an idempotency key; a repeated key returns the first result and
   never re-executes [SO, seven rules; CJ "Customer taps twice"].
2. A transition and its outbox event commit in one database transaction [TS].
3. Money is never taken without the merchant being credited: an unclear outcome is resolved by
   pacs.028 before anyone is told "done"; the bank releases the hold on reject [CJ].
4. Late signatures for `CANCELLED` or `EXPIRED` requests are rejected [CJ].
5. Only the bank's orchestrator moves money; the engine only instructs [SO].

**Decisions (ADR-0016).** Payment requests hand an approved payment to the engine inside the
approval transaction. Until the real connector, the engine calls the bank simulator with account
tokens, never IBANs. An instruction the bank never answers is cancelled, and the payment is
declined only when the bank confirms the cancellation. Inquiries count once answered; EX-01 is
raised by time. The debtor reference is Transit-encrypted and cleared once the outcome is known: on CREDITED
or DECLINED, on a REJECTED that cannot be retried, or when a technical reject's 30-minute retry
window ends (ADR-0047 changed this from "once the bank accepts"). A payment lives in the payer
bank's cell.

### 4.6 FaceReader and liveness evidence

On the phone: trusted capture (attestation, real camera), face geometry → embedding, rPPG
pulse, deepfake and replay check, match against the on-phone template, then key release from
Secure Enclave or StrongBox [SO, Face reader]. Targets: about 1.5 s median, first-look success
≥ 97%, false match ≤ 1 in 100,000 [DP stage R; CJ].

The server never receives images or templates. It receives a **liveness evidence record**:
match, liveness, rPPG and deepfake scores; camera integrity; attestation result; device model,
OS and SDK version; model version; per-step durations [BRD, face check record]. **Decision
(ADR-0007)**: the record is sent as base64url bytes and the signed challenge carries
`SHA-256(record bytes)`, so the hash is unambiguous without JSON canonicalisation. The gateway
checks every score against the tenant's thresholds.

### 4.7 Fraud and risk engine

Score 0–100 in under 100 ms with the top five reasons and the model version [DP stage S].
Bands [CJ; BRD]: Low 0–39 approve; Medium 40–69 step-up liveness then approve; High 70–89
hold up to 15 min; Critical 90–100 decline, freeze FacePal on the device for 24 h, alert the bank.
Rules run before the model. Until stage S, a deterministic rules-only scorer stands in.

### 4.8 Payment request service and trust engine

**Payment request** [CJ, How the request reaches the phone; DP stage J]:

1. POS or merchant creates a request: tenant, merchant, terminal, amount, currency, order
   reference. The service returns a request ID valid for 120 s, bound to that terminal and amount.
2. It issues a 128-bit nonce and a short link `https://pay.facepal.example/r/<id>?sig=…` signed
   ES256 with FacePal's link key (PKCS#11; SoftHSM locally). The app verifies the link
   signature before any payment screen opens (fake QR or POS defence).
3. The same link is presented as NFC NDEF, QR (PMA "Quick" format, behind an interface until
   the PMA specification is confirmed) and push.

**Signed challenge** (`contracts/challenge.schema.json`) [CJ, What the signature covers]:
request ID, tenant, amount and currency, merchant ID and name, terminal ID, source account
reference (token), nonce, request issue time, signing time, device ID and key ID, liveness
evidence hash. **Decision (ADR-0007)**: the approval is a compact JWS, `alg: ES256`,
`kid: <device key ID>`, `typ: facepal-approval+jws`, whose payload is the challenge.

**Trust engine** checks, in this order, refusing on the first failure with a specific code:

| Check | Refusal code |
|-------|--------------|
| JWS well formed, `alg` exactly ES256 | `APPROVAL_MALFORMED` |
| Key ID known, device active, not revoked, same tenant | `DEVICE_UNKNOWN` / `DEVICE_REVOKED` |
| ECDSA P-256 signature valid against the registered public key | `SIGNATURE_INVALID` |
| Request exists and is `CREATED` | `REQUEST_NOT_PENDING` |
| Every signed field equals the stored request (amount, currency, merchant, terminal, tenant, nonce) | `FIELD_MISMATCH:<field>` |
| Issue time + 120 s not passed; signing time not in the future (skew 5 s) | `EXPIRED` / `CLOCK_SKEW` |
| Nonce not seen before (Redis replay store, TTL 10 min) | `REPLAY` |
| Evidence hash matches the record; attestation passed; camera real; scores within tenant thresholds | `EVIDENCE_*` |

Signing keys are only reached through PKCS#11; services never handle raw private keys [DP].

**Decisions (ADR-0014).** Payment requests live in a site-wide database so the payer's cell can
read a request made in the merchant bank's cell; the device check's "same tenant" is the payer's
bank. The nonce is claimed last, so a refused look does not use up the request. Further refusal
codes: `FIELD_MISMATCH:source_account_ref` (not one of the customer's accounts),
`FIELD_MISMATCH:device_id`, `FIELD_MISMATCH:key_id`, `FIELD_MISMATCH:step_up`,
`EVIDENCE_HASH_MISMATCH`, `EVIDENCE_MALFORMED`, `EVIDENCE_ATTESTATION_FAILED`,
`EVIDENCE_CAMERA_NOT_REAL`, `EVIDENCE_DEVICE_ROOTED`, `EVIDENCE_MATCH_LOW`,
`EVIDENCE_LIVENESS_LOW`, `EVIDENCE_RPPG_LOW`, `EVIDENCE_DEEPFAKE_HIGH`. Thresholds are per bank
in `tenants/<id>.yaml` (`face_check`).

### 4.9 FPID vault, tenants and device registry

FPID record [SO, FPID table]: random 128-bit FPID number; identity link to iDplus; bank account
reference (iBURAQ alias or account token); network token references; wallet references; device
bindings (public key, attestation); face template **reference** only; consent and limits;
signatures. References are encrypted field by field through Vault Transit backed by the HSM; a
database dump must show no readable account reference [DP stage K]. Revoking a device makes its
next approval fail within 1 s. Switching FacePal off deletes the FPID's references and revokes
every device and token.

Decisions (ADR-0015): a derived Transit key with context `<tenant>/<fpid>`, so a ciphertext
cannot be moved to another row; a Transit HMAC for "one FPID per customer"; device key ID is
the key's RFC 7638 thumbprint; enrolment face scans are judged by the trust engine; sandbox
attestations only for sandbox banks until stage P verifies Play Integrity and App Attest. The
trust engine's device lookup gets account references decrypted, inside the cell only.

### 4.10 Contracts and the bank connector

Contracts in `contracts/` [DP stage C]:

- `openapi/payment-v1.yaml`: payment requests, approvals, results, refunds, enrolments, device
  revocations (phone, POS and bank-facing).
- `openapi/merchant-v1.yaml`: merchant API: create request, long-poll result, cancel, refund;
  HMAC-SHA256 webhooks [DP stage M].
- `openapi/gateway-v1.yaml`: the bank dashboard contract from [BRD, FacePal Gateway integration
  contract].
- `events/*.avsc`, `challenge.schema.json`, `iso20022/` mapping notes for pacs.008, pacs.002,
  pacs.028, camt.056 and camt.029.

Conventions [BRD]: OAuth 2.0 client credentials over mutual TLS; one tenant per token;
`Idempotency-Key` on every POST, PUT and PATCH (24 h); W3C `traceparent`; ISO 8601 UTC;
cursor paging; RFC 9457 problem details; 429 with `Retry-After`.

**Bank connector** [SO, Script 3; DP stage O]: receives verified instructions as JWT (ES256,
`aud` = bank ID, `jti` = idempotency key) over mutual TLS, verifies with the gateway's JWKS,
rejects replays by `jti` from a local SQLite cache, and calls the bank orchestrator through an
adapter. Claims: `fpid_bank_ref`, `merchant_iban`, `amount`, `currency`, `end_to_end_id`,
`payment_id`.

**Decisions (ADR-0019).** Every message carries a new `jti`, which a connector accepts once; the
engine's fixed idempotency key travels as its own signed claim (`idempotency_key`) and as the
orchestrator's `Idempotency-Key`. The design's "`jti` = idempotency key" would have refused the
engine's own retries. Claims follow `contracts/connector/instruction-claims.schema.json`. A
refund names only the original transfer. Lifetime is at most 5 minutes.

The engine:
- signs with `instruction-key-1` in the HSM;
- calls the instructed bank's connector (`connector.url` in its tenant file) over mutual TLS with
  its own client certificate;
- reads only 2xx and 404 as answers about the money.

payment-request publishes the key in FacePal's JWKS. The connector:
- makes its own key in the bank's HSM (`keygen` prints the CSR FacePal signs);
- keeps its replay cache and result queue in SQLite;
- delivers results to payment-v1 `submitBankResult`, which the cell router allows for connector
  certificates only and the engine accepts only from the instructed bank.

Releases are reproducible archives signed with cosign through a KMS key, so banks can verify
offline. `contracts/connector/connector-v1.yaml` is the connector's own API.

### 4.11 Merchant webhooks

`FacePal-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, t + "." + body)>`; receivers
reject signatures older than 5 minutes [BRD Events; DP stage M]. Merchants ship only on the
signed webhook, never on the browser callback [SO].

**Decisions (ADR-0017).** Merchant OAuth clients are named `mer.<bank>.<merchant>`; the edge
gives them their own caller class, allowed on merchant-v1 only. The engine pushes a fact for
every transition and refund to the merchant API, which applies each once and in `seq` order and
turns it into a webhook and a long-poll answer. Webhook secrets are Transit-encrypted; each
attempt is signed when sent; retries back off from 10 s to 2 h, nine attempts in all. Webhook URLs
must be public HTTPS. A refund is a new credit from the merchant to the payer that names the
original end-to-end ID; the payment is REFUNDED once refunds equal its amount.

**Notifications (ADR-0018).** Every push, webhook and live-stream event leaves through
`services/notifications`. Services hand it a fact over an internal API with the event ID as
Idempotency-Key; it keeps endpoints, webhook secrets and push tokens (Transit, key
`notifications`), signs, retries and records each delivery in PostgreSQL, and dead-letters
what it gives up on to `facepal.notification_dlq.v1`. Pushes carry the request ID and a display
line with no digits, and are retried for 15 s only. The dashboard's live monitor is an SSE
stream per bank, fed from the event topics, with a 500-event replay buffer and 25 s responses.

### 4.12 Non-functional targets

| Target | Value | Source |
|--------|-------|--------|
| Availability | 99.99% monthly | [TS] |
| Risk decision | p95 < 100 ms | [TS] |
| Gateway work per payment | p95 < 300 ms | [TS] |
| Tap to Approved | median < 6 s | [TS; CJ] |
| Unknown iBURAQ status resolved | 99% within 60 s | [TS] |
| Throughput at launch | 2,000 payments/s across 4 cells; 1,000/s tested peak per cell | [TS] |
| RPO / RTO | 0 / < 5 min | [SO; TS] |
| Live event display | < 2 s p95 | [BRD] |

## 5. Data that never reaches a server

Face images, face templates, card numbers (outside the PCI segment) and private keys. The API
schemas have no field for them; the edge rejects payloads containing them [TS, Data rules].

## 6. Open points carried from the source documents

- PMA licence for third-party use of iDplus checks [SO].
- PMA unified QR specification for the "Quick" format [CJ].
- Duress gesture (off by default) [CJ].
- Synchronous vs. asynchronous replication between sites [TS].
- The original v1.0 solution components document must be added and reconciled with this file.
