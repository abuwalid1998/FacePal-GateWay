# ADR-0050: Where the remaining dashboard reports come from

Status: Accepted (stage U part 5h)
Deciders: head of payments operations (payment and exception reports), fraud lead (face and fraud
reports), compliance officer (RP-28 and the deferred regulatory reports), solution architect
(contracts, which service answers)
Related: ADR-0030 (getReportData, masking, watermark, kept files), ADR-0039 (lakehouse reports),
ADR-0040 (face checks), ADR-0041 (fraud centre), ADR-0043 (customers and the iBURAQ cap),
ADR-0044 (merchant activity), ADR-0047 (recalls and refunds), BRD "Report catalogue" and RP-F1 to
RP-F5

## Context
The BRD lists 32 reports. Eleven run today: RP-01, 03, 04, 05 and 30 from the transaction engine
(ADR-0030), RP-21 to 24 from the lakehouse through the reconciliation service (ADR-0039), and
RP-31 and 32 from the dashboard BFF's own tables. The other 21 appear in the catalogue as "not
available yet".

Their figures now exist in the cell, spread over four owners: the transaction engine (payments,
exceptions, recalls, refunds), the risk engine (face checks, assessments, alerts, cases,
watchlists, rule proposals), the FPID vault (enrolments and devices) and the lakehouse (merchant
months). Three reports have nothing to stand on yet: RP-26 and RP-27 need formats that the BRD
says must be confirmed with the bank's compliance team before build, and RP-29 needs complaint and
dispute records, which no service keeps.

## Options considered

| | Option | For | Against |
|---|---|---|---|
| A | Each report is answered by the service that owns its records, as `getReportData` with gateway-api routing the report's path to that owner (as RP-21 to 24 go to reconciliation) | Same as R1: aggregates worked out in SQL where the rows are; no customer row leaves its service; one contract operation | Four services each keep report SQL |
| B | Everything from the lakehouse | One place for all reports | Risk, face and vault data are not in the lakehouse yet (ADR-0038 sends events, not all tables); daily builds make daily reports a day late |
| C | The BFF pages the owners' list APIs and adds up | No new cell code | Moves customer rows out of the cell to count them (rejected for R1 in ADR-0030); slow for a million rows (RP-F1) |

## Decision
Option A. `getReportData` gains the 18 report IDs below in its enum (additive). Each owner
answers under `/internal/gateway/v1/reports/{id}` for the bank in `X-FacePal-Tenant`, every cell
a string or null (counts, decimal amounts, 4-decimal rates), and gateway-api's `upstreams.yaml`
names the owner path by path as each one is built. The BFF allow-lists each report's columns as
before.

| Report | Owner | What a row is |
|---|---|---|
| RP-02 hourly volume and peak load | transaction engine | per day and hour: payments, the busiest minute's count, and that minute's share of the bank's `rate_limits.per_second` × 60 (capacity used) |
| RP-06 exception resolution | transaction engine | per resolver (bank user ID) and type: resolved within and outside the service level, from `exception_changes` |
| RP-07 channel and funding mix | transaction engine | per month, channel and funding source: payments and value. The channel (in-store or online) is passed at hand-over from payment requests from now on; older payments say `unknown`. There is no wallet funding yet |
| RP-25 recalls and refunds | transaction engine | per kind, status and currency: requests, approved by a checker, amounts asked and returned |
| RP-09 face check performance | risk engine | per day: checks, passed, step-up and failed rates; failures by step |
| RP-10 face fraud attempts | risk engine | per day, FF type and device model: attempts |
| RP-11 device and SDK health | risk engine | per device model, OS and SDK version: checks and failures |
| RP-13 score distributions | risk engine | per month and score (match, liveness, deepfake, fraud score): counts in tenths |
| RP-14 fraud alerts summary | risk engine | per priority, type, status and age band: alerts |
| RP-15 fraud case register | risk engine | one row per case: ID, status, payments, value, number of parties by kind, outcome, dates. No FPID or device: the case view has them, masked by role |
| RP-16 fraud losses and value saved | risk engine | per month and currency: confirmed fraud value, and the part of it declined or held (value saved). Recoveries by recall are in RP-25: the risk engine does not see recalls |
| RP-17 false positive analysis | risk engine | per rule or reason: genuine customers stepped up, held or declined (alerts closed genuine, checks labelled genuine) |
| RP-18 watchlist report | risk engine | per entry: kind, the value masked as the reads mask it (merchant IDs in full), hits in the period, added and expiry |
| RP-20 rule and threshold change log | risk engine | one row per proposal: rule, value, status, maker and checker (bank user IDs), dates |
| RP-28 limits and caps compliance | risk engine (regulatory) | per month and currency: payments checked, declined by each limit reason, and breaches (a payment not declined whose amount was over the limit applied); the assessment keeps the amount and the limit it applied from now on |
| RP-12 enrolment and re-enrolment | FPID vault | per week: new FPIDs, devices added to an existing FPID, re-enrolments requested, FPIDs with and without an iDplus link |
| RP-08 merchant activity | lakehouse (reconciliation) | per month, merchant and currency: payments, value, refunds, refund value, fees, net. Disputes: none recorded yet, so no column |
| RP-19 merchant risk | lakehouse (reconciliation) | per month and merchant: risk level and refund rate (the provisional bands of ADR-0044). Dispute rate: as RP-08 |

Deferred, and left "not available": RP-26 (the Financial Follow-Up Unit's format), RP-27 (the PMA
activity return's template) and RP-29 (no complaint or dispute records).

## Consequences
- Every new report is aggregates or registers of bank staff actions; RP-15 and RP-18 carry no
  customer identifier in clear. ADR-0030's rule stands: a customer column must be named and masked.
- RP-28 is regulatory: `reports.regulatory`, kept 10 years with its hash (RP-F4, RP-F5).
- Until a report's owner serves it, gateway-api routes its path to the transaction engine, which
  answers 404, and the BFF keeps it "not available".
- The hand-over now carries `channel`, and the engine refuses fields it does not know: deploy the
  transaction engine before payment requests, or hand-overs fail until both are out. A dashboard
  refund keeps its checker (`refunds.checker_sub`) for RP-25.
- Scheduling (RP-F2), PDF and Excel output and the report builder (RP-F6) are still to come.

## As built (stage U part 5h, eight commits)
- RP-15 has one row per case and currency (a case may hold payments in two currencies; a payment
  never assessed has none). RP-19 is per month, merchant and currency, as the Merchants page is.
  Status columns are named `alert_status`, `case_status` and `proposal_status`, and RP-25's
  `request_type` and `request_status`, so the dashboard does not label them "End state".
- RP-28: the risk engine's migration V8 keeps, on each assessment, the limits it applied (the
  lower of the customer's and the bank's) and the day's total. Older assessments are counted as
  "limits not recorded", never as breaches.
- RP-18 shows the watchlist as it stands: an entry removed from the list is gone (the list is
  replaced whole and keeps no history). RP-12 counts an FPID's latest re-enrolment request only,
  and "without iDplus link" is always zero, as the vault enrols only verified customers.
- RP-16 counts each confirmed payment once; the Fraud centre's statistics (FD-09) still add
  value saved per alert, so a payment with two confirmed alerts counts twice there.
- RP-08, RP-19 and RP-23 take a `merchant_id`; a lakehouse column named `*_e4` is served as a
  four-digit decimal string.
- 29 of the 32 reports now run; RP-26, RP-27 and RP-29 stay "not available".
