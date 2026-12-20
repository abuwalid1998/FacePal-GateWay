# Pilot bank and iBURAQ end-to-end test plan (stage X.3)

Owner: head-of-payments-operations, with the pilot bank's test lead. The bank runs these cases
in its own test environment against FacePal staging and the iBURAQ test service; FacePal runs
the same cases first against the simulators (`sim/iburaq`, `sim/bank`) in the sandbox. The
bank signs the results; this file never carries a result FacePal has not seen signed.

Every failure the sandbox can simulate is a case below (checked by
`tests/approvals/test_outside_plans.py`), so nothing the code handles goes untested against the
real systems. The expected outcome is what the code does today, with the file that decides it.

## Before testing

- The bank's connector is installed and enrolled (`connector/`, stage O) and its integration
  status is green on the dashboard's Integrations page.
- Test customers are enrolled with the bank's test accounts; balances and limits are set so each
  case can be triggered by the bank rather than by a simulator scenario header.
- Both sides log the payment ID and the ISO 20022 end-to-end ID of every case. Nobody shares
  account references or customer data outside the bank's test environment.
- TODO(head-of-payments-operations): agree the test window, the bank's test lead and how the bank
  triggers each failure on its side (some need iBURAQ's test team).

## Credit transfer (pacs.008 and pacs.002 through iBURAQ)

| Case | Scenario | How the bank triggers it | Expected outcome | Bank result |
|------|----------|--------------------------|------------------|-------------|
| IB-01 | `accept` | an ordinary payment within limits | payment CREDITED; customer and merchant see Approved; `payment.final` after settlement | TODO(head-of-payments-operations) |
| IB-02 | `reject` | credit to a closed beneficiary account (AC04) | payment REJECTED with the reason mapped for the customer; no retry offered | TODO(head-of-payments-operations) |
| IB-03 | `reject-technical` | iBURAQ technical reject (AB05) | REJECTED, raised as a technical exception the bank may retry once from the dashboard (`exceptions/Exceptions.kt`, U 5g) | TODO(head-of-payments-operations) |
| IB-04 | `limit` | amount over the scheme limit (AM02) | REJECTED with a limit reason; the customer is told the amount is too large | TODO(head-of-payments-operations) |
| IB-05 | `delay` | iBURAQ answers late but within its window | payment stays SENT, then CREDITED when pacs.002 arrives; the terminal shows Approved within the 6 s median target | TODO(head-of-payments-operations) |
| IB-06 | `drop-accept` | the pacs.002 accept is lost on the way | SENT moves to UNKNOWN after 10 s; the pacs.028 inquiry finds it accepted; CREDITED within 60 s (`state/Transitions.kt`) | TODO(head-of-payments-operations) |
| IB-07 | `drop-reject` | the pacs.002 reject is lost | UNKNOWN after 10 s; the inquiry finds it rejected; REJECTED and any hold released | TODO(head-of-payments-operations) |
| IB-08 | `drop-pending` | iBURAQ never decides | UNKNOWN; inquiries repeat; after the last one an exception appears on the dashboard for the bank to act on, and reconciliation settles it the next day | TODO(head-of-payments-operations) |

## Recall (camt.056 and camt.029)

| Case | Scenario | How the bank triggers it | Expected outcome | Bank result |
|------|----------|--------------------------|------------------|-------------|
| IB-09 | `recall-refuse` | the beneficiary bank refuses the recall (RJCR) | recall shown as refused on the dashboard; the payment stays CREDITED | TODO(head-of-payments-operations) |
| IB-10 | `recall-pending` | the beneficiary bank does not answer the recall | recall stays pending; the dashboard shows it waiting with its age | TODO(head-of-payments-operations) |
| IB-11 | `accept` then recall | the beneficiary bank accepts the recall (ACCR) | recall accepted; the merchant is notified; the refund appears in the next reconciliation | TODO(head-of-payments-operations) |

## Bank checks before sending (the bank's own core through the connector)

| Case | Scenario | How the bank triggers it | Expected outcome | Bank result |
|------|----------|--------------------------|------------------|-------------|
| BK-01 | `no-funds` | balance below the amount | declined before iBURAQ with an insufficient-funds reason; nothing held | TODO(head-of-payments-operations) |
| BK-02 | `blocked` | the account is blocked | declined with an account-blocked reason; nothing held | TODO(head-of-payments-operations) |
| BK-03 | `daily-limit` | the day's spending plus this amount is over the daily limit | declined with a daily-limit reason | TODO(head-of-payments-operations) |
| BK-04 | `over-facepal-limit` | amount over the FacePal limit the bank set | the bank asks for step-up; after the customer confirms on the phone the payment is sent; without it, it expires | TODO(head-of-payments-operations) |
| BK-05 | `timeout` | the bank's core never answers | the engine stops waiting, the payment fails with the bank-unavailable reason and nothing is debited; a later retry with the same Idempotency-Key gives the same answer | TODO(head-of-payments-operations) |
| BK-06 | `slow` | the bank's core answers slowly | the payment completes, slower; past 300 ms at p95 for ten minutes `FacePalPaymentLatencyHigh` fires | TODO(head-of-payments-operations) |
| BK-07 | `unavailable` | the bank's core returns 503 | the engine retries on its timer and the payment fails with bank unavailable if the bank stays down; nothing is debited; 5xx answers count against the error budget (`FacePalErrorBudgetBurnFast`) | TODO(head-of-payments-operations) |

## Day-after checks

| Case | Scenario | How the bank triggers it | Expected outcome | Bank result |
|------|----------|--------------------------|------------------|-------------|
| RC-01 | `accept` reconciliation | the bank runs its end-of-day file with all cases above | three-way match finds every payment; breaks only where the cases left one by design (IB-08) | TODO(head-of-payments-operations) |
| RC-02 | `accept` statements | the bank downloads the merchant statement and fee report | totals match the bank's own records to the minor unit | TODO(head-of-payments-operations) |

## Sign-off

TODO(head-of-payments-operations): the bank's test lead signs each result and the plan as a
whole; the signed copy goes into [PMA-14](../pma-pack/PMA-14-bank-hosted-components.md) and the
go-live checklist.
