# ADR-0048: The sandbox bank holds new devices from the iBURAQ cap

Status: Accepted (stage U, after part 5g)
Deciders: fraud lead (risk rules and FacePal's defaults), solution architect (sandbox tenants)
Related: ADR-0023 (risk rules and bands), ADR-0024 (holds), ADR-0043 (customer limits and the
iBURAQ cap), BRD CU-04, FF-09

## Context
Since ADR-0043 a customer's FacePal limits are the lower of the bank's limits and the iBURAQ cap,
which is ILS 1000.00 a payment and 4000.00 a day by default (`fpid-vault` `iburaq.caps`). The risk
engine applies the customer's limits before any band (LIMIT_EXCEEDED, reason
LIMIT_CUSTOMER_PER_PAYMENT).

FacePal's ILS risk defaults (`RiskPolicy.DEFAULT_LIMITS`) were set before the cap, in stage S:

| Setting | ILS default | Under the 1000.00 cap |
|---|---|---|
| `new_device_hold_from` (floor at High) | 2000.00 | can never apply |
| `high_value_from` (FF-09 takeover, +30) | 1000.00 | applies only at exactly 1000.00 |
| `night_review_from` (+10 at night) | 500.00 | applies |

Two end-to-end tests broke on this since part 5c. `TestRiskHighIsHeldForTheBank` paid 2500.00
and `TestRiskCriticalDeclinesAndBlocksTheDevice` paid 1000.00, both from customers enrolled at
500.00 a payment, so both were declined LIMIT_EXCEEDED before any band was reached.

## Options considered

| | Option | For | Against |
|---|---|---|---|
| A | Lower FacePal's ILS defaults (for example the new-device hold to 1000.00) | Every bank gets a reachable hold | Changes fraud rules for every bank; the fraud lead's decision, with the model's calibration and the risk-ML evaluation behind it |
| B | Enrol the test customers above the cap | Tests pass unchanged | Relies on a known gap (enrolment does not check the ceiling, skipped.md); breaks when the gap is closed, and tests a case no real customer can reach |
| C | The sandbox bank uses the bank's right to be stricter: `new_device_hold_from: "1000.00"` in `tenants/sbkb.yaml`; the tests' customers enrol at the cap and the High case pays 1000.00 | No change to FacePal's rules; the tests stay inside the rules a real customer meets; the tenant file shows a bank how to make the hold reachable | FacePal's defaults stay unreachable for banks that do not set it |

## Decision
Option C. Sandbox Bank B holds a new device's payment from 1000.00. The risk tests' customers
enrol at the iBURAQ cap (1000.00 and 4000.00). The High case pays 1000.00: the new-device floor
(65) holds it, while its own score (takeover +30, model 5, +10 at night) stays below the floor.
The Critical case pays 1000.00 as before, now within the customer's limit.

The defaults themselves are left to the fraud lead (option A), with the question recorded in
docs/stages/skipped.md.

## Consequences
- `make e2e` covers every risk band again.
- Any Sandbox Bank B payment of 1000.00 or more from a device first seen that day is held. No
  other end-to-end test pays that much.
- Until the fraud lead decides, a bank that keeps FacePal's ILS defaults never holds a new
  device on amount, and FF-09 takeover fires only at the cap.
