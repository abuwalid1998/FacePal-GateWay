# ADR-0030: Reports: where the figures come from, the watermark, and the kept file

Status: Accepted (stage U part 4)
Deciders: solution architect, compliance lead, product owner
Related: ADR-0026 (dashboard BFF), ADR-0027 (dashboard reads), ADR-0028 (exceptions),
ADR-0029 (integration status), BRD "Report catalogue" and RP-F1 to RP-F6

## Context
The BRD lists 32 reports in seven groups. Each runs on demand or on a schedule, in Arabic or
English, as PDF, Excel or CSV, and is masked for the requester's role. RP-F1 asks for runs with
parameters, up to a million rows in 5 minutes. RP-F3 asks for a watermark with the requester's
name and the time on every page or sheet. RP-F4 asks for a hash on regulatory reports (RP-26 to
RP-28) and an immutable copy. RP-F5 asks for history and files kept 13 months, regulatory ones
10 years. R1 names RP-01, 03, 04, 05, 09, 10, 14, 21, 22, 26, 31 and 32.

gateway-v1 had no report operations. Of the R1 reports, the transaction engine holds the data
for RP-01, 03, 04 and 05, and the BFF holds it for RP-31 (sessions, role changes) and RP-32
(its audit log). The face, fraud and reconciliation reports (09, 10, 14, 21, 22) and the
suspicious transaction draft (26) need services that are not built yet. The integration
incidents of ADR-0029 also give RP-30.

## Options considered
1. Where the figures are worked out:
   - (a) The BFF pages through `searchPayments` and adds up rows itself.
   - (b) One gateway-v1 read, `getReportData`, owned by the service that holds the data. It
     returns aggregates worked out in SQL, a few rows per day, never a customer field.
   - (c) A reporting warehouse fed from the event stream.
2. Formats in R1:
   - (a) PDF, Excel and CSV generated on the server.
   - (b) CSV generated on the server and kept, and a print view in the dashboard that the
     browser prints or saves as PDF. Excel later.
3. Where the watermark goes:
   - (a) Only on the screen.
   - (b) In the file itself, first and last lines, and on every printed page.

## Decision
- **1(b).** Paging a million payments through the BFF would move customer rows out of the cell
  only to add them up. A warehouse is the right home once scheduling and the full catalogue
  arrive (R2), but no R1 report needs one. `getReportData` (GET `/reports/{report_id}`,
  additive) takes `from` and `to` as dates in `time_zone` (at most 400 days) and an optional
  `merchant_id`. It answers `columns` and `rows`, every cell a string or null: counts, decimal
  amounts and 4-decimal rates, never floats. The transaction engine serves RP-01, 03, 04, 05 and
  30 under `/internal/gateway/v1`, for the payer's bank only:
  - RP-01: payments per day, funding source and currency, with credited, failed, in progress,
    success rate and credited value. There are no fee or channel columns yet: payments do not
    record either.
  - RP-03: failed payments by end state, reason code and the station that stopped them, with
    their share of all payments.
  - RP-04: p50 and p95 per station and end to end, and how many took over 10 seconds, for
    account payments. Card payments answer through the acquirer (ADR-0025). The percentiles
    are nearest rank (`percentile_disc`).
  - RP-05: open exceptions now, by type and age band, with those past their service level.
    The period does not change it.
  - RP-30: per service, the incidents that overlap the period, the minutes not Operational and
    the Operational share, up to now.
  The BFF builds RP-31 (users who have signed in, with roles at the last sign-in, sign-ins and
  role changes in the period, and dormant after 90 days) and RP-32 (audit entries with their
  hashes) from its own tables.
- **Who may run what.** The policy is asked per report, failing closed: `reports.run` for the
  operational reports, `reports.regulatory` for RP-26 to RP-28, `admin.users_roles` for RP-31
  and `admin.audit_log` for RP-32. Running a report changes nothing, so a view grant (V) lets a
  user run it. The act grant (A) on `reports.run` is kept for scheduling (RP-F2, R2). ADM holds
  neither report permission, so ADM reaches RP-31 when the Admin module is built. AUD can run it
  from Reports now.
- **Masking.** No report served now has a customer column. The BFF allow-lists each report's
  columns and refuses an answer whose columns differ (`UNEXPECTED_REPORT`), so a customer field
  cannot reach a file unmasked by accident. A report that does carry customer fields (RP-15,
  RP-18, RP-26) must name them and mask them as the reads do (ADR-0027) when it is built.
- **2(b), 3(b).** The CSV is RFC 4180, UTF-8 with a byte-order mark so spreadsheet programs read
  Arabic names. Its first lines are the report, period and time zone, then the watermark:
  "Requested by {name} ({user ID}) at {time}. Confidential: for the bank's staff only." The
  watermark is repeated as the last line. A cell that would run as a spreadsheet formula
  (starting with `=`, `+`, `-`, `@`, tab or return) is prefixed with an apostrophe. The
  dashboard's print view puts the same watermark at the foot of every printed page and repeats
  the column headings.
- **Kept file and hash (RP-F4, RP-F5).** Each run is a row in `report_runs`: what was asked, by
  whom, the figures for the screen, the CSV exactly as delivered, and its SHA-256. The download
  serves the stored bytes with `X-Content-SHA256`, so any copy can be checked against the stored
  hash. Rows are kept 13 months, regulatory ones 10 years, and are deleted on the next run once
  past `keep_until`. Each run and download is an audit entry (`report.run`, `report.download`).
- **Runs are writes.** `POST /api/reports/runs` takes an Idempotency-Key. The run ID comes from
  the requester and the key, so a repeat returns the stored run and does not ask the gateway
  again. A user sees and downloads only their own runs, and the policy is asked again on each
  open, since roles may have changed since the run.
- **Limits.** A run over 100,000 rows is refused (`TOO_MANY_ROWS`, choose a shorter period).
  The aggregated reports stay far below that. Only RP-32 over a long period can reach it.

## Consequences
- Seven reports run in R1 (01, 03, 04, 05, 30, 31, 32). The catalogue lists the other 25 as
  coming in a later release, so users see what exists. RP-09, 10, 14, 21, 22 and 26 remain R1
  work: they wait for the face-check, fraud-alert and reconciliation services, and RP-26 for
  the Financial Follow-Up Unit format the BRD asks compliance to confirm.
- The file is stored in the BFF's database, inside the bank's deployment. That is fine for R1
  volumes. Object storage with a retention lock is the immutable copy RP-F4 asks for once
  regulatory reports exist.
- Scheduling and delivery by email or SFTP (RP-F2), Excel and server-side PDF, the report
  builder (RP-F6) and Arabic column names inside the CSV come with R2. The screen already shows
  Arabic column names and values.
