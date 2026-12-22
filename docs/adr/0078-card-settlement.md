# ADR-0078: Card payments are matched against the acquirers' settlement, in a run of their own

Date: 2026-12-22. Status: accepted. Stage V. Security review needed (PCI contract, token service).

## Context

Card payments settle through the merchant's acquirer and the scheme, never iBURAQ, so ADR-0035 left
them out of reconciliation. As a result a card payment stayed CREDITED for ever: it was never FINAL
and never billed, and nobody would have noticed one the acquirer did not pay (EX-07).

## Options

1. How the file arrives: (a) the token service asks each acquirer; (b) the merchant's bank's
   connector uploads it; (c) reconciliation asks the acquirers itself.
2. Who may see which lines: (a) the token service cuts the file to one bank's cards; (b)
   reconciliation gets the whole file.
3. Runs: (a) a second run per date, `rail` card; (b) a fourth source in the same run.
4. When a payment counts as missing: (a) four days after the end of its day; (b) the next day.
5. A late acquirer: (a) ask again quietly, then a FAILED run from 06:00; (b) an alert only.

## Decision

1(a), 2(a), 3(a), 4(a), 5(a).

- Only the token service holds the acquirers' addresses and certificates, and only it knows whose
  card made a payment. An acquirer's file covers cards of many banks, so no bank, and no cell, is
  given all of it. 1(b) would hand one bank another bank's customers' payments.
- card-acquiring-v1 gains `getSettlement` (1.1.0): the day's lines with payment ID, amount,
  currency and time. token-v1 gains `getCardSettlement`, for reconciliation only
  (`contracts/callers.yaml`). Neither carries anything of a card.
- All of a bank's acquirers must have answered before the day is handed over; a part of it would
  look like missing payments. That must not delay the iBURAQ match, hence 3(a).
- Rules: settled and credited with the same amount is **matched**, and the payment becomes FINAL
  and is billed; a different amount is `amount_differs`; settled but not credited is
  `missing_in_facepal`; credited and not settled is carried for four days, then
  `missing_in_acquirer` (new kind). A break an earlier day reported is not reported again, and a
  payment that settles after all is matched.
- The engine's export takes `rail=card`: every open card payment however old, and those changed
  since the day began, so a rerun finds what the first run made FINAL.

## Consequences

- A line for a payment FacePal never sent belongs to no bank: the token service logs its count as
  an error, and no run shows it.
- After three days CardRuns stops asking for a missing file. An operator can still start the run
  (`POST /internal/v1/reconciliation/runs` with `rail` card), or put the file by hand.
- Deploy order: transaction engine and token service, then reconciliation, then the lakehouse's
  dbt image (its models read the event's new `rail` field), then the BFF. The first card runs will
  bill the card payments already credited in the last days.
- Card refunds and chargebacks still do not exist (ADR-0025), so a settlement line is always a
  purchase. The acquirers' real formats and delays are to be confirmed with each acquirer.
