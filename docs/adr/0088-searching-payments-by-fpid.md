# ADR-0088: Payment search takes an FPID; phone and account wait for a decision

Date: 2026-12-22. Status: accepted. Stage U. Amends ADR-0027.

## Context

BRD TX-01 wants any single key to find a payment: payment ID, end-to-end ID, iBURAQ reference,
account, FPID or phone. The search took the first two. A customer's payments could be reached only
from the Customers page.

## Options

1. Keep the FPID in the engine's index and search there.
2. The BFF asks the FPID vault for the customer's devices and searches by device, as the Customers
   page does (CU-05).

## Decision

Option 2. An FPID in the search box, or in an export of the list, becomes a search by that
customer's devices. An FPID nobody has gives an empty list. No contract changes.

## Consequences

- It finds payments made from at most the customer's 20 devices, as the Customers page does.
- **Phone** cannot be searched: FacePal does not hold a phone number.
- **Account** needs a keyed hash of each account in the vault, and a decision on which roles may
  search by a customer's account number.
- **iBURAQ reference** needs the engine to keep the reference the connector reports.
