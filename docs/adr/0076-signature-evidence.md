# ADR-0076: The approval is kept encrypted and checked again when read

Date: 2026-12-22. Status: accepted. Stage U, module 3 (Transactions). Security review needed.

## Context

TX-06: signature evidence (key ID, signature valid, signed challenge, device attestation, liveness
evidence hash). "A tampered payment shows 'Signature invalid' in red." Until now the approval was
checked once and thrown away, so nobody could show it later in a dispute.

## Options

1. What is kept: (a) the signed approval itself; (b) the verdict at approval time.
2. Where: (a) the transaction engine, with the payment; (b) the trust engine.
3. Protection: (a) encrypted by Vault Transit, bound to the payment ID; (b) plain in the database.
4. A key no longer registered: (a) say it cannot be checked; (b) call the signature invalid.

## Decision

1(a), 2(a), 3(a), 4(a).

- A stored verdict (1b) would still say "valid" after someone changed the payment's row.
- The payment-request service hands the approval and the attestation result to the engine with the
  payment. The engine encrypts them into `payment_approvals` in the same transaction. Moving the
  ciphertext to another payment makes it unreadable.
- On each read the engine asks the trust engine (`POST /internal/v1/approval-evidence`) to verify
  the signature with the registered key, and to compare what was signed with the payment as it is
  stored now. The answer is valid only when both agree, and it names the fields that differ.
  A revoked phone's key still verifies what it signed before.
- The nonce and the account reference are never in an answer. The BFF rebuilds the answer from an
  allow-list, masks device and key IDs for masked roles, and audits each opening.

## Consequences

- Payments from before this release have no evidence: 404 EVIDENCE_NOT_KEPT.
- Deploy order: trust engine, then transaction engine, then payment-request. The engine refuses
  unknown members, so payment-request must not send `approval` to an older engine. Roll back in
  the opposite order.
- The approval holds the account token and the nonce, both useless without the phone's key, but
  they are the reason it is encrypted.
