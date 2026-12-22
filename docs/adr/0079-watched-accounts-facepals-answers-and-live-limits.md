# ADR-0079: Watched accounts by fingerprint, FacePal's answers in the tenant file, live limits

Date: 2026-12-22. Status: accepted. Stage U. Security review needed (risk-v1, risk engine, vault).

## Context

Four things were left out of the Fraud centre and Customers (ADR-0041, ADR-0043):

1. FD-07 names accounts among the watchlists, and the risk engine never sees the debited account.
2. A model-level rule change (the band edges) waits as AWAITING_FACEPAL with nothing to answer it.
3. The vault's ceiling for a customer's limits (CU-04) reads the tenant file, not the changes the
   bank's fraud manager approved since (FD-08).
4. A device's "last used" (CU-02) is its newest face check, so a role without face checks sees none.

## Options

1. Accounts: (a) the connector reports the debited account with the outcome; (b) payment-request
   sends the signed account reference to the risk engine; (c) both sides use a fingerprint of it.
2. Answers: (a) a FacePal console; (b) an operator endpoint; (c) a reviewed line in the tenant file.
3. Ceiling: (a) the risk engine publishes its limits as events; (b) the vault asks for them.
4. Last use: (a) an event from the trust engine; (b) the vault notes its own device lookup.

## Decision

1(c), 2(c), 3(b), 4(b).

- **Accounts.** 1(a) would alert only after the money moved. In 1(b) the risk engine would hold
  account references. Instead a watched account is `acf_` and 40 hex digits of SHA-256 over the
  bank and its reference (`AccountFingerprint`). The BFF makes it from what the analyst types,
  before the proposal is stored, audited or shown; payment-request makes it from the reference the
  phone signed. An IBAN or a card number is refused. A hit raises the same P2 alert, which names
  the kind and never the account.
- The fingerprint has no key. Whoever knows an account reference can make its fingerprint, which
  is what the match needs; a guessable reference scheme could be searched by someone with the
  list. The list stays inside the cell and the bank's own fraud team, so this is accepted.
- **Answers.** `rule_decisions` in the bank's tenant file: proposal ID, approved or rejected. The
  review of that commit is FacePal's approval and git keeps who gave it, as for every other
  FacePal decision about a bank. The risk engine applies each once at start, within FacePal's
  limits. A waiting proposal is logged with its ID and listed in RP-20.
- **Ceiling.** risk-v1 gains `getBankLimits`, for the vault only. When the risk engine does not
  answer in a second the vault uses the file: the risk engine judges every payment anyway, so a
  limit set too high is never spent.
- **Last use.** `devices.last_used_at`, written by the trust engine's lookup at most once an hour.
  It means "an approval from this device was checked", not that a payment was approved.

## Consequences

- The analyst sees a code for a watched account, not the reference; the reason field says why it
  is there. Adding a reference that is already listed changes nothing.
- Removing an override FacePal approved takes a new proposal, as for the bank-level rules.
- Release order: risk engine, then payment-request and the FPID vault, then the BFF and the web.
