# Stage T: Card token service (can follow the pilot)

Status: Built, awaiting review

Goal: Customers can pay from a linked Visa or Mastercard without FacePal seeing card numbers

Depends on: K, L

Build: Token service in an isolated network segment; Visa Token Service and Mastercard MDES sandbox clients; token lifecycle; card path through the acquirer; PCI DSS controls and evidence

Tasks:

- [x] T.1 Token service in an isolated namespace
- [x] T.2 VTS and MDES sandbox clients
- [x] T.3 Token lifecycle and card path through the acquirer
- [x] T.4 Data loss prevention test for card-like numbers

Agent prompt:

```text
Read docs/design/ component 13 and docs/stages/T.md. Build services/token- service in its own namespace with strict network policies. Use scheme sandbox APIs only. Add a data loss prevention test that fails if any 13 to 19 digit card-like number appears in logs or databases outside the segment.
```

Done when:

- [x] A sandbox card is tokenised, used for a payment and deleted
- [x] a scan proves no card numbers exist outside the segment

Human review: Security lead, PCI assessor

Notes from the plan:

Account-to-account payments through iBURAQ are the pilot default, so stage T can move after the pilot if time is short.

What was built and what changed from the plan:

Built in three parts: the decisions, contracts and card simulator (part 1, ADR-0025), the token
service (part 2), and the card path through the vault, the connector and the engine, with the
segment's deployment, the end-to-end test and the DLP scan (part 3).

- T.1 Token service in an isolated namespace (`services/token-service`, Go):
  - It runs once per site, alone in the `pci` namespace (`facepal.io/zone: pci`), on its own
    tainted `pci` node group, from the `pci` ApplicationSet and Argo CD project, which may deploy
    into `pci` only. Kyverno gives `pci` a default-deny NetworkPolicy and requires signed images
    pinned by digest, as in the cells (policy test added).
  - Its NetworkPolicy (`deploy-pci/values.yaml`) admits only the FPID vault and the transaction
    engine of any cell. Egress goes only to its database, Vault, DNS, telemetry, the engines'
    card results, and HTTPS 443 to public addresses (schemes and acquirers). The base chart
    gained `allowFromCellServices` and `allowEgressToCellServices` for that.
  - Vault: database role, Transit key `token-service` and Kubernetes login bound to the `pci`
    namespace only (`configure.sh`). Scheme and acquirer secrets and client certificates are
    read from its own KV path.
  - The edge never routes to an internal contract: the cell router now loads only contracts
    whose server is https, so `risk-v1` and `token-v1` stay in-cluster. This also fixes the
    router tests, which had failed since `risk-v1` was added in stage S.
- T.2 VTS and MDES sandbox clients: VTS with `x-pay-token` (HMAC-SHA256), MDES with OAuth 1.0a
  (RSA-SHA256 and a body hash), both over mutual TLS when certificates are configured
  (`libs/go/schemeauth`, 4 tests). `sim/cards` plays the issuer's push provisioning, VTS, MDES
  and the acquirer (9 tests). The request shapes follow the parts of the schemes' token
  requestor APIs this flow uses. They are not yet checked against the schemes' live sandbox
  documentation, which needs FacePal's token requestor onboarding.
- T.3 Token lifecycle and the card path:
  - The bank links a card through its connector (`linkCard`), with only the issuer's opaque
    push-provisioning payload. The connector refuses any card-like value in what it forwards.
    The FPID vault stores the card as a `network_token` account named by its `card_ref`.
    Unlink and switch-off queue the token deletion in the same transaction and retry it.
  - A payment whose source is a `ctr_` reference is fixed to the card rail. The engine's state
    machine is unchanged: the token service answers like a bank. It gets a cryptogram from the
    scheme, authorises at the merchant's acquirer, and reports `CREDITED` to the engine in the
    card holder's bank's cell (`CARD_RESULTS_URL` with `{cell}`, from the tenant file).
  - Card refunds are declined with `CARD_REFUND_NOT_SUPPORTED`.
  - Tests: token service 5, FPID vault 61, transaction engine 202 (card rail included).
- T.4 Data loss prevention:
  - `libs/go/dlp` holds the rule. A hit is a 13 to 19 digit run, standing alone as a word or
    written in groups of four, that starts with 2 to 6 (the major networks) and passes Luhn.
    Hits are reported masked (first six, last four).
  - The token service's tests apply it to its own tables and logs. `tests/dlp` applies it to
    every table of every database on the e2e PostgreSQL server: outbox events, audit rows and
    the token service's own database included. It also scans every service log except the card
    simulator's, which plays the issuer.

End to end (`make e2e`, `tests/e2e/cards_test.go`):

- A Sandbox Bank B customer links a Visa card and a Mastercard through the bank's connector.
- The phone pays a Sandbox Bank A merchant with each card. Both are credited through the
  simulated acquirer, and the token service confirms each outcome.
- Unlinking deactivates the tokens at the scheme, and a later approval with the old card
  reference is refused (`FIELD_MISMATCH:source_account_ref`).
- The DLP scan then read 602 rows in 43 tables and 21 log files and found no card number. With
  a planted number in a log line and in a table row, it failed and showed each masked.
- All 15 e2e tests pass.

Changed from the plan:

- The token service runs once per site, not once per cell. The cells reach it at
  `token-service.pci`, and it routes card results back by the card holder's bank's cell
  (ADR-0025, amendment).

Open items, with the security lead and the PCI assessor:

- Scheme notifications have no ingress yet. They need a mutual TLS listener with the schemes'
  CAs, which comes with certificate exchange at onboarding. Until then a token the scheme has
  suspended or deleted shows only when it is used: the scheme refuses the cryptogram and the
  payment is declined (`CARD_SUSPENDED`, `CARD_DELETED`).
- Whether the segment needs its own YugabyteDB cluster rather than its own database and
  credentials.
- Real VTS and MDES onboarding, an ISO 8583 adapter if the pilot acquirer needs one, and the
  PCI DSS evidence pack.
