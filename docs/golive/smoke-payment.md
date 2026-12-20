# Production smoke payment (stage Y.5)

Owner: head-of-payments-operations, with a platform engineer and the pilot bank's operations
desk. The stage is done when a payment of a small amount between staff accounts at the pilot bank
succeeds in production. This is done by people with real phones and staff accounts; no script
makes it (`scripts/env.sh smoke production` refuses).

## Before

- Every item in the [go-live checklist](checklist.md) above "Go live" is ticked.
- Two staff members of the pilot bank, each with an account, the bank's app with the FacePal SDK
  (staff cohort) and an enrolled face. One acts as the customer, one as the merchant's cashier
  with a terminal or the test shop at a staff merchant.
- The bank's operations desk is on a call, watching its dashboard.
- The amount: TODO(head-of-payments-operations): agree a small amount with the bank (for example
  1.00 ILS), written here as a decimal string.

## Steps

1. The cashier starts the payment for the agreed amount.
2. The customer approves with their face in the bank's app.
3. Check, and record the time of each:
   - the terminal shows Approved;
   - the bank's dashboard shows the payment CREDITED, with the same payment ID;
   - the customer's account is debited the amount and the staff merchant's credited, in the
     bank's own system;
   - the trace in Tempo runs from the phone's request to the bank connector (trace ID only).
4. Refund the payment from the merchant side and check the refund arrives.
5. The next day: the reconciliation run matches both payments, and the merchant statement shows
   them.

## Record

Write the payment ID, the times, the trace ID and the people present in the go-live record. No
account references, names or face data. If any step fails, stop, open an incident
([incident.md](../runbooks/incident.md)) and do not continue the rollout.
