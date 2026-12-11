# ADR-0025: Card tokens and the card path

- Status: proposed (security lead; PCI assessor; solution architect)
- Date: 2026-12-11
- Deciders: security lead, solution architect, payments lead
- Stage: T

## Context
Customers may fund a payment from a linked Visa or Mastercard. FacePal must never see the
card number (docs/stages/T.md, "Never store card numbers; use token references"). The design
gives the rest:
- Setup step 8 links cards as network tokens (customer journey).
- At payment time the gateway sends the network token, not the card number, to the merchant's
  acquirer, which runs a normal card authorisation through the network (customer journey,
  "Path 3").
- Card payments settle on the scheme's schedule. Account-to-account through iBURAQ stays the
  default.
- Component 13, the token service, lives in a PCI zone. Card numbers outside that segment
  must not exist, and a scan must prove it.

The stage asks for:
- a token service in an isolated namespace with strict network policies;
- Visa Token Service (VTS) and Mastercard MDES sandbox clients;
- the token lifecycle and the card path through the acquirer;
- a data loss prevention (DLP) test for 13 to 19 digit card-like numbers outside the segment.

## Options considered
1. How a card reaches the scheme:
   - (a) the bank app or the bank sends the card number to FacePal, and the token service
     encrypts it for the scheme;
   - (b) issuer push provisioning: the issuer prepares an opaque payload with the scheme (an
     MDES push account receipt, or a VTS encrypted payment instrument), and FacePal passes it on.
2. Where a card link enters FacePal:
   - (a) straight into the token service from the edge;
   - (b) through the bank's connector and the FPID vault, like enrolment, with the vault
     calling the token service inside the cell.
3. Language of the token service:
   - (a) Kotlin and Spring Boot, like the other payment services;
   - (b) Go, like the connector and the edge.
4. How the transaction engine pays with a card:
   - (a) new states for card authorisation and capture;
   - (b) a card rail behind the engine's existing bank interface: the token service answers an
     instruction like a bank does (SENT or DECLINED) and reports CREDITED or REJECTED.
5. How the engine knows that a source is a card:
   - (a) the account type travels from the FPID vault through the trust engine;
   - (b) card references have their own form, `ctr_` plus a ULID, which only the token service
     mints, and the FPID vault refuses that form for any other account type.
6. What the token service sends the acquirer:
   - (a) ISO 8583 messages;
   - (b) a small JSON API that FacePal defines and acquirers implement, like connector-v1 for
     banks.
7. What the DLP test scans:
   - (a) the source tree;
   - (b) what the running services wrote: every database dump and every log outside the
     segment, after an end-to-end card payment.

## Decision
- **1(b): FacePal never handles a card number.** The bank (as issuer) asks the scheme for a
  push-provisioning payload and forwards it in `linkCard` (payment-v1, `provisioning_payload`,
  at most 8,192 characters). FacePal cannot read it. The token service passes it to MDES
  (`tokenize` with `pushAccountReceipt`) or VTS (provisioned token enrolment with the
  encrypted payment instrument), and stores only the scheme's token reference (encrypted), the
  last four digits, the scheme, the status and the token expiry. Option (a) would put a card
  number in FacePal's memory and in scope for every service on its path.
- **2(b): through the connector and the FPID vault.** `POST /v1/fpids/{fpid}/cards` and
  `DELETE /v1/fpids/{fpid}/cards/{cardRef}` come from the customer's bank, as enrolment does.
  The vault checks the FPID belongs to that bank, calls the token service, and links the card
  as a `network_token` account. Switching FacePal off deletes every card at the scheme. The
  phone already signs `source_account_ref`, so choosing a card for a payment needs no change
  to the challenge.
- **3(b): Go.** The token service is the only service that holds a network token's digits
  (briefly, in memory) and talks to the schemes and acquirers. Go keeps the PCI segment's
  code, dependencies and image small, and the repository already has Go libraries for logs,
  money, tenants, PostgreSQL and Vault.
- **4(b): a card rail behind the bank interface.** The state machine (red zone) is unchanged:
  - AUTHORISED → SUBMITTED: the engine sends a card instruction to the token service.
  - SUBMITTED → SENT: the acquirer approved the authorisation. The token service then reports
    CREDITED (approved) on `POST /internal/v1/card-results`.
  - SUBMITTED → DECLINED: the issuer or the network declined (the ISO 8583 response code is
    kept as the reason).
  - SENT → UNKNOWN → CREDITED or REJECTED: a status request, as for a bank.
  - A cancellation reverses the authorisation.

  For a card payment, CREDITED means the authorisation was approved and the merchant will be
  paid on the scheme's settlement; the merchant sees "Approved" as for an account payment.
- **5(b): `ctr_` references.** No change to the trust engine or the hand-over. Cards are
  linked only through `linkCard`: enrolment refuses a `network_token` account, and no other
  account type may use the `ctr_` form.
- **6(b): `contracts/pci/card-acquiring-v1.yaml`.** It is the only contract that carries a
  network token's digits and a cryptogram, so it sits apart from `contracts/openapi/` and only
  the token service uses it, over mutual TLS. Field names still avoid `pan`, `card_number`,
  `cvv` and `expiry_date`; no card security code exists anywhere. A real acquirer that speaks
  only ISO 8583 gets an adapter behind this contract.
- **Scheme clients:** VTS requests carry `x-pay-token` (HMAC-SHA256 with the shared secret)
  over mutual TLS; MDES requests are signed with OAuth 1.0a (RSA-SHA256 and a body hash).
  Keys and secrets come from Vault references. Sandbox base URLs only. The request shapes
  follow the parts of the schemes' token requestor APIs that this flow uses. They must be
  checked against the schemes' current sandbox documentation when FacePal's token requestor
  onboarding gives access; `sim/cards` plays both schemes until then.
- **Isolation:** the token service runs in the `pci` namespace (`facepal.io/zone: pci`):
  - ingress only from the FPID vault and the transaction engine;
  - egress only to its database, Vault, DNS, the scheme sandboxes and the acquirers.
- **7(b): scan what was written.** `tests/dlp` scans every PostgreSQL database except the
  token service's, every service log and every event payload for 13 to 19 digit runs that
  pass the Luhn check. It fails on any hit. The end-to-end card test runs it after a card is
  tokenised, used and deleted. The token service's own database is scanned too: it must not
  hold card or token digits either, so the segment's at-rest data passes the same scan. A
  source-tree scan (a) would flag the simulators' test cards, which belong to the "scheme"
  and the "issuer", not FacePal.

## Consequences
- payment-v1 gains `linkCard` and `unlinkCard` (additive). The FPID vault, the connector and
  the transaction engine gain a small card path each; the trust engine is unchanged.
- `sim/cards` plays the issuer's push provisioning, VTS, MDES, the card network and the
  acquirer. Its sandbox card numbers live only in the simulator.
- PCI scope: the token service, its database and the `pci` namespace. The provisioning payload
  that passes through the connector and the FPID vault is encrypted for the scheme, and FacePal
  holds no key to it.
- Card refunds go through the acquirer as a refund authorisation; until that is built, a refund
  of a card payment is declined with `CARD_REFUND_NOT_SUPPORTED`.
- Open items: real VTS and MDES onboarding (token requestor IDs, keys, certificate exchange);
  an ISO 8583 adapter if the pilot acquirer needs one; the PCI DSS evidence pack with the
  assessor.

## Amendment (stage T, part 3): deployment, results and the DLP rule
- **Once per site, not per cell.** Options: (a) a token service in every cell namespace, like
  the other services; (b) one per site in `pci`. Chosen (b): a single small PCI segment per
  site, with its own node group, Argo CD project (`pci`, deploys into `pci` only) and Vault
  login bound to `pci`. The cells reach it at `token-service.pci`.
- **Card results go to the payer's cell.** A payment runs in the cell of the payer's bank
  (ADR-0014). The token service posts `CREDITED` to `CARD_RESULTS_URL` with `{cell}` set to
  the card holder's bank's cell from its tenant file.
- **Scheme notifications wait for onboarding.** Options: (a) route them through the edge's
  partner listener; (b) a separate listener that trusts only the schemes' CAs. Chosen (b),
  built when the certificates are exchanged. The partner listener trusts FacePal's partner
  CA, not the schemes'. Until then the token service admits only the FPID vault and the
  engines. A token the scheme suspends or deletes is found when it is next used, and that
  payment is declined.
- **The DLP rule** (`libs/go/dlp`): a 13 to 19 digit run that stands alone as a word, or four
  digit groups split by spaces or dashes. It must start with 2 to 6 and pass Luhn. Options:
  (a) any Luhn-valid run of digits, even inside longer runs or words; (b) the rule above.
  Chosen (b). Under (a), digit runs inside IBANs, nanosecond timestamps and hex digests would
  be flagged: by estimate, the SHA-256 fingerprints stored in one e2e run alone would give
  about one false hit. Rule (b) still matches every card number of the major networks. Hits are
  reported masked.
- **The edge loads only public contracts.** The cell router skips any contract whose first
  server is not https (`risk-v1`, `token-v1`), so an internal API never gets an edge route.
