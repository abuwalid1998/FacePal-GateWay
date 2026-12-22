# Simulators (stage I)

Synthetic partners for tests, `make dev` and the sandbox. No real bank, account or person.

| Simulator | Package | Port | Plays |
|-----------|---------|------|-------|
| iBURAQ | `sim/iburaq` | 8092 | the instant payment system: pacs.008 in, pacs.002 out, pacs.028, camt.056 recalls answered by camt.029, reconciliation file |
| Bank | `sim/bank` | 8091 | every sandbox bank: accounts, holds, limits, sends pacs.008, reports results to FacePal |
| iDplus | `sim/idplus` | 8093 | digital identity checks at enrolment |
| Push | `sim/push` | 8089 (FCM, admin), 8443 (APNs, TLS) | Firebase Cloud Messaging and Apple Push, for the notification service (stage N) |
| Cards | `sim/cards` | 8095 | the card world for stage T (ADR-0025): issuer push provisioning, Visa Token Service and Mastercard MDES (token requestor APIs), the card network and its issuers, and an acquirer running `contracts/pci/card-acquiring-v1.yaml` |
| Sign-in | `sim/signin` | 8105 | Keycloak for the bank dashboard (stage U, ADR-0033): a bank realm's code flow with PKCE (roles, `amr`), client-credentials tokens for gateway-v1 (`facepal-clients`), the JWKS. Users through `POST /admin/users`, chosen with `login_hint` |

Load-test payers (stage W, ADR-0051): `LOAD_CUSTOMERS=<n>` makes the bank simulator add `n`
synthetic customers at `LOAD_BANK` (default `sbkb`), `cus_load_00001` onwards, each with one ILS
account of 100,000.00 and the same daily limit; their account tokens are `acct_tok_cus_load_<n>_1`
(`sim/seed` `LoadPopulation`, at most 99,999).

## Choosing a failure

Send `X-Sim-Scenario: <name>` on the request, or arm it ahead of time when the request starts
elsewhere (an end-to-end test drives the phone, the engine calls the bank):

```bash
curl -X POST localhost:8091/admin/scenarios -d '{"key":"<debtor IBAN or payment ID>","scenario":"no-funds","times":1}'
```

`times: -1` keeps it armed until `DELETE /admin/scenarios`.

## Customer journey failures and how to trigger them

| "When something goes wrong" row | Simulator | Scenario | Test |
|---------------------------------|-----------|----------|------|
| Not enough money in the account | bank | `no-funds`, or customer `cus_003` (balance 0.00) | `TestDeclines` |
| Over the customer's own FacePal limit | bank | `over-facepal-limit`, or any amount above `FACEPAL_LIMIT` (500.00) | `TestOverTheFacePalLimitNeedsStepUp` |
| Over the bank's or iBURAQ's daily limit | bank / iBURAQ | `daily-limit`, customers with limit 100.00; iBURAQ `limit` | `TestDeclines`, `TestOutcomes` |
| Account frozen, closed or under AML review | bank | `blocked` | `TestDeclines` |
| Customer taps twice, or the POS retries | bank / iBURAQ | send twice with the same Idempotency-Key / end-to-end ID | `TestDuplicateInstruction`, `TestDuplicates` |
| Bank does not answer (EX-10 retry) | bank | `timeout` (nothing done), `slow:<dur>` (done, answer late) | `TestBankTimeout…`, `TestSlowAnswer…` |
| iBURAQ status unknown after pacs.008 | iBURAQ | `drop-accept`, `drop-reject`, `drop-pending`, `delay:<dur>` | `TestStatusUnknownIsResolvedByPacs028`, `TestStatusStaysUnknown…` |
| Merchant's bank rejects the credit | iBURAQ | `reject` (RJCT AC04) | `TestMerchantsBankRejects…` |
| A technical reject FacePal retries (EX-02, ADR-0047) | iBURAQ, then the bank | `reject-technical` (RJCT AB05); the bank takes the rejected payment again once under a new Idempotency-Key, and iBURAQ the same end-to-end ID as a new message | `TestEX02ARejectedTransferMayBeSentAgain`, `TestEX02ARejectedPaymentIsSentAgainOnceUnderANewKey` |
| Bank or iBURAQ outage | bank | `unavailable`; iBURAQ unreachable | `TestBankOrIburaqUnavailable` |
| Identity not confirmed at enrolment | iDplus | `no-match`, `suspended`, `unavailable` | `TestVerifications` |
| The merchant's bank refuses a recall, or has not answered yet (ADR-0047) | iBURAQ, armed by end-to-end ID | `recall-refuse` (RJCR CUST), `recall-pending` (no camt.029 yet) | `TestRS06RecallIsAnsweredWithCamt029`, `TestRS06RecallRefusalsAndTheWindow` |

Failures detected on the phone or by the trust and risk engines (face mismatch, liveness,
replay, fake link, rooted phone, risk bands) are not simulator scenarios: they are tested in
the trust engine (stage J), the SDK (stage P) and the risk engine (stage S).

## Card simulator (stage T)

Sandbox cards (scheme test numbers; they exist only here):

| Card | Scheme | Behaviour |
|------|--------|-----------|
| ending 1111 | visa | approves up to its 5000.00 ILS balance |
| ending 0002 | visa | issuer declines, `05` |
| ending 0069 | visa | not eligible for a token |
| ending 4444 | mastercard | approves up to its 5000.00 ILS balance |
| ending 5100 | mastercard | 10.00 ILS balance, then `51` |

- `POST /issuer/v1/push-provisioning` `{scheme, card_number, expiry_month, expiry_year}` (expiry
  12/2030): the issuer's side. It answers `{provisioning_payload}`, an opaque MDES push account
  receipt or VTS encrypted payment instrument, which the bank forwards to FacePal's `linkCard`.
- VTS (`apiKey` query and `x-pay-token`): `POST /vts/provisionedTokens`, `.../{id}/payment`
  (token digits and a cryptogram), `.../{id}/suspend|resume|delete`.
- MDES (OAuth 1.0a RSA-SHA256, nonces checked once): `POST
  /mdes/digitization/static/1/0/tokenize|suspend|unsuspend|delete`,
  `/mdes/remotetransaction/static/1/0/transact`.
- Acquirer: `/acquirer/v1/authorisations` (card-acquiring-v1). The network checks the token,
  its expiry and a one-time cryptogram (10 minutes); the issuer checks the status and the
  funds. ISO 8583 codes: `14` unknown or deleted token, `54` wrong expiry, `63` bad or reused
  cryptogram, `62` suspended, `05`, `51`. `GET
  /acquirer/v1/settlements/{date}` is the day's settlement file (UTC day of the approval).
- Admin: `POST /admin/tokens/{ref}/status {status}` changes a token as the issuer would and
  notifies the token requestor (VTS signed with `x-pay-token`); `GET
  /admin/cards/{last4}/tokens` lists a card's tokens and statuses, never digits.
- Scenarios: `scheme-unavailable`, `not-eligible` (by card last four or token reference),
  `acquirer-unavailable`, `acquirer-slow:<dur>`, `issuer-decline`, `settle-missing`,
  `settle-amount:<amount>` (by payment ID), `settlement-not-ready` (by date).
- Where VTS and MDES encrypt an answer for the token requestor (`encTokenInfo`,
  `encryptedPayload`), the simulator answers in clear inside the sandbox.

## Reconciliation file

iBURAQ writes `iburaq-recon-<date>.csv` to `RECON_DIR` every day at `RECON_AT` (UTC, default
00:00) for the previous day; `POST /admin/reconciliation?date=YYYY-MM-DD` writes one now and
`GET /v1/reconciliation/<date>` returns it.

## Bank simulator API (the stage L connector stub speaks this; stage O replaces it)

- `POST /v1/instructions` (Idempotency-Key): `{payment_id, end_to_end_id, debtor_iban |
  debtor_account_ref, creditor_iban, creditor_bic, creditor_name, amount, currency,
  step_up_confirmed, callback_url}` → `202 {status: SENT}` or `200 {status: DECLINED |
  STEP_UP_REQUIRED, reason_code}`. A repeat with the same key returns the first answer.
  FacePal names the payer's account by the token the bank issued at enrolment,
  `acct_tok_<customer>_<n>` (for example `acct_tok_cus_005_1`); only the bank resolves it.
- Refund (stage M, ADR-0017): the same call with `original_end_to_end_id` and no debtor or
  creditor. The bank debits the original payment's merchant and credits its payer through
  iBURAQ. Declined with `NOT_REFUNDABLE` if the original is unknown, not credited or itself a
  refund, and with `AM02` if refunds would exceed the original amount.
- `POST /v1/instructions/{payment_id}/cancellations` (Idempotency-Key): FacePal's
  compensation when an instruction got no answer (ADR-0016). Never seen → `{status:
  CANCELLED}`, and a late copy is declined with reason `CANCELLED`; otherwise the instruction's
  current status (`SENT`, `CREDITED`, ...), which FacePal then follows.
- `POST /v1/instructions/{payment_id}/status-requests` (Idempotency-Key): pacs.028 to iBURAQ;
  → `{status: SENT | CREDITED | REJECTED, reason_code}`.
- `GET /v1/instructions/{payment_id}/messages` (ADR-0075): the ISO 20022 messages the bank sent and
  received for the payment, oldest first, each with its raw XML.
- `POST /v1/instructions/{payment_id}/recalls` (Idempotency-Key, ADR-0047) with
  `{original_end_to_end_id, reason_code}`: camt.056 to iBURAQ, answered by camt.029. → `{status:
  SENT | ACCEPTED | REJECTED | DECLINED, reason_code}`. ACCEPTED returns what is left of the
  payment after refunds, from the merchant to the payer, once. Declined with `RECALL_EXISTS` while
  another key's recall is open, `NOT_RECALLABLE` for a payment not credited or a refund, and
  `RECALL_WINDOW_PASSED` 72 hours after crediting. The same key repeats the final answer.
- Result callback to `callback_url`: `{payment_id, end_to_end_id, status: CREDITED | REJECTED,
  reason_code}`, retried; FacePal must treat repeats as no-ops.

## Push simulator (stage N)

Plays FCM HTTP v1 and APNs for `services/notifications`. It needs the public halves of the test
FCM service-account key (RSA, `FCM_PUBLIC_KEY_FILE`) and APNs signing key (P-256,
`APNS_PUBLIC_KEY_FILE`), and a TLS certificate for the APNs port (`APNS_TLS_CERT_FILE`,
`APNS_TLS_KEY_FILE`). `tests/e2e/run.sh` makes all of them at start and deletes them at exit;
none is committed, so the simulator is not part of `make dev`.

- `POST /token`: exchanges a service-account assertion (RS256, checked) for an access token.
- `POST /v1/projects/{project}/messages:send`: FCM; refuses a message whose data holds anything
  but `request_id`, or a notification with anything but a body.
- `POST /3/device/{token}` on the APNs port (HTTP/2): checks the ES256 provider token and topic.
- `GET /admin/inbox/{token}?wait=<s>`: what a test phone received (`platform`, `request_id`,
  `display`, `received_at`); waits up to 30 s for the first push.
- `POST /admin/tokens/{token}/unregistered`: the token answers as uninstalled from now on.
- `POST /admin/tokens/{token}/failures?count=<n>`: the next n pushes to the token fail (503).
