# ADR-0043: The FPID vault serves Customers; blocks and re-enrolment act through the device lookup

Status: Accepted (stage U part 5c)
Deciders: security lead (contracts, gateway-api, trust engine, dashboard policy), data protection
officer (FPID vault), fraud lead, head of operations
Related: ADR-0026 (gateway-v1, maker-checker), ADR-0040 (face checks in the risk engine),
ADR-0041 and ADR-0042 (Fraud centre, optional checker), BRD "Customers (CU)",
solution overview "iBURAQ caps"

## Context
gateway-v1 has had the five Customers operations since stage U part 1 (`getCustomer`,
`blockCustomer`, `unblockCustomer`, `changeCustomerLimits`, `forceReEnrolment`), but nothing
serves them. The BRD asks for:

- CU-01 a profile with token references only, never a card number or face data;
- CU-02 devices, each with its last 10 face checks;
- CU-03 a block of a customer or a single device, with a reason code, that takes effect at the
  gateway within 5 seconds;
- CU-04 limits within the bank's product limits and the iBURAQ caps, a limit above the cap
  refused with a clear message;
- CU-05 payment and face check history that matches transaction search for the same customer;
- CU-06 a forced re-enrolment that the next payment attempt starts in the app.

The customer limits the vault stores at enrolment (`per_payment`, `per_day`) are not enforced
anywhere today. The BRD's matrix has no permission for changing limits or forcing re-enrolment,
and its maker-checker table names neither.

## Options considered
1. Owner of the Customers operations: (a) the FPID vault, which holds FPIDs, devices, accounts
   and consents; (b) a new customer service reading the vault.
2. How a block reaches payments: (a) a block table in the vault that the device lookup reads, so
   the trust engine (which never caches the lookup) refuses the next approval; (b) an event to the
   risk engine's device blocks (`DEVICE_BLOCKED`), which the trust engine does not see before
   the payment is created; (c) both.
3. How payments are tied to a customer for CU-05: (a) a new `fpid` column on the engine's payments;
   (b) the device IDs the engine and the risk engine already keep, which the vault maps to the
   customer.
4. Where the iBURAQ caps live: (a) the vault's configuration; (b) a scheme file shared by every
   service; (c) each bank's tenant file.
5. Who may change limits and force re-enrolment, the BRD naming neither.

## Decision
- **1(a).** The FPID vault serves all five operations under `/internal/gateway/v1`, with the
  actor and checker headers gateway-api forwards. gateway-api's `upstreams.yaml` names it once
  it does (part 2/5), and its egress allows the vault.
- **2(a).** A new `blocks` table (scope `customer` or `device`, a reason code, the reason, who,
  when, an optional expiry, when lifted and by whom). The device lookup the trust engine calls on
  every approval (`/internal/v1/devices/by-key/{keyId}`) answers `status: SUSPENDED`, no account
  references and `refusal: FACEPAL_BLOCKED` while a block on the customer or that device is
  active; it already answers `REVOKED` for a switched-off FPID. SUSPENDED is a status every trust
  engine already refuses, so a trust engine older than this change still fails safe
  (DEVICE_REVOKED); a current one refuses with the `refusal` code. The lookup is not cached, so
  the block takes effect on the next approval, well within 5 seconds. The router's lookup
  (`/public`) and its 10-second cache are left alone: it routes, it does not decide, and the
  phone must reach the trust engine to hear why it was refused.
  - Reason codes: `FRAUD_SUSPECTED`, `CUSTOMER_REQUEST`, `DEVICE_LOST`, `DEVICE_COMPROMISED`,
    `COMPLIANCE`, `OTHER`. `BlockRequest.reason_code` is optional in the contract (additive);
    the vault records `OTHER` when it is missing, and the dashboard always sends one.
  - Lifting a block keeps the row (lifted_at, lifted_by): the history is the customer's
    attestation and block history on the profile.
- **Re-enrolment (CU-06).** `forceReEnrolment` sets `reenrolment_requested_at` on the FPID. Every
  device enrolled before that moment is then answered `SUSPENDED` with `refusal:
  REENROLMENT_REQUIRED`, and the trust engine refuses with that code; both SDKs map it to their
  enrolment flow, which enrols a new device key for the same FPID. Each phone must enrol again
  on its own: nothing is cleared, a new device is simply later than the request. A block wins
  over a re-enrolment request.
- **3(b).** `searchPayments` and `listFaceChecks` gain a repeatable `device_id` filter (at most
  20). The dashboard asks the vault for the customer's devices, revoked ones included, then asks
  both with the same device IDs, so CU-05's history and transaction search agree by construction.
  No new column holds the FPID on a payment.
- **4(a).** The vault's configuration holds the iBURAQ caps per currency
  (`facepal.iburaq.caps`), set at launch to the figures of Instructions No. 7 of 2024 (ILS
  1,000.00 per payment, 4,000.00 per day). The PMA has amended them since, so operations must set
  the current figures; a currency with no cap configured is bounded by the bank's limits alone.
  The bank's product limits are its tenant file's `risk.limits.<currency>` (`max_payment`,
  `max_daily`), FacePal's own where the file sets none. The ceiling is the lower of the two, per
  currency. Rule changes approved in the Fraud centre (ADR-0041) lower the risk engine's limits
  without the vault knowing; the risk engine applies them at payment time all the same.
  - `changeCustomerLimits` refuses with 422: `LIMIT_ABOVE_IBURAQ_CAP` or `LIMIT_ABOVE_BANK_LIMIT`,
    with a `detail` that names the ceiling. `getCustomer` returns the ceiling as `limit_caps`, so
    the dashboard can say it before sending.
- **Enforcing customer limits.** The device lookup returns the FPID's limits; the trust engine
  passes them to payment-request in its verification answer, and payment-request sends them to
  the risk engine as an optional `customer_limits` on the assessment (risk-v1, additive). The
  risk engine applies the lower of the bank's and the customer's limits, with the decline code it
  already has (`LIMIT_EXCEEDED`) and a reason that says which limit.
- **5.** No new permissions: the matrix is the BRD's, typed again in the policy tests.
  - `change_customer_limits` uses `customer.unblock`, the BRD's one customer control with a
    maker and a checker: FRA makes, FRM checks, approval expires in 24 hours. Raising a limit
    weakens a control, as lifting a block does; the contract already asks for a checker.
  - `force_re_enrolment` uses `customer.block`: FRA, FRM, CMP and CSA act without a checker.
    It tightens a control, as a block does.
  - When the BRD names roles for either, the policy follows it.

## Consequences
- The trust engine, the vault's device lookup, gateway-v1, risk-v1 and the dashboard policy are
  red zones: every part of this change is flagged for security review, and the vault parts for
  the data protection officer.
- The Customer profile gains `payment_methods` (type, label and a masked token reference),
  `blocks`, `reenrolment_requested_at`, `limit_caps` and, per device, `platform`, `enrolled_at`
  and `attestations` (type and the SHA-256 of the evidence, never the evidence). Payment methods
  are the account's ID, type and the bank's label: the vault never decrypts a reference to show
  it. "Last used" and
  the last 10 face checks come from the risk engine through `listFaceChecks?device_id=`.
- A customer limit below a payment now declines it: the e2e enrolments use limits that suit
  their payments.
- Blocks placed from the Fraud centre (ADR-0041) now take effect: they were refused until now
  for want of an owner.
