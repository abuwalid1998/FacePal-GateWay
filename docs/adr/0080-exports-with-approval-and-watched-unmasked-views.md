# ADR-0080: Exports of the payments list, approval of large files, watched unmasked views

Date: 2026-12-22. Status: accepted. Stage U. Security review needed (dashboard policy).

## Context

A check of the BRD against the dashboard found four "Must" items that were neither built nor listed:

1. TX-02 asks for a column chooser, and TX-08 for the Transactions list as a file.
2. BR-11: a file above 10,000 rows needs a supervisor or a fraud manager.
3. BR-10: a user over the daily number of unmasked views is reported to a supervisor. The BFF
   recorded the views, but nobody counted them.
4. The permission table gives "Export data to file" to seven roles. Engineers and viewers could
   still download a report they may only read.

## Options

1. The list's file: (a) a new report run stored like the others; (b) a file made while the user
   waits, and not kept; (c) the browser writes the rows it already has.
2. Approval: (a) attach it to the finished file; (b) an action like every other with a checker,
   naming the exact list.
3. The unmasked-view limit: (a) block the user; (b) tell the supervisors and carry on.
4. The two limits: (a) deployment settings; (b) bank settings, changed by maker and checker.

## Decision

1(b), 2(b), 3(b), 4(b).

- **List as a file.** `GET /api/payments/export` pages the gateway 500 rows at a time with the
  page's filters and columns, masks as the page does, and answers CSV or Excel with the same
  watermark, formula guard and hash as a report. 1(a) would keep a second copy of customer data.
  1(c) would skip the audit log and the approval. At most 100,000 rows, two files at a time in
  each replica; a gateway failure half way gives an error, never half a file. The audit entry
  (`payments.export`) is written before the first byte leaves and holds the filters, the columns and
  the number of rows. The search box is free text, so the entry says only that it was used.
- **Approval.** `export_data` is a policy action: permission `data.export`, checkers SUP and FRM,
  24 hours to decide. The target is `payments` with the format, columns and filters, or a report
  run. Running it changes nothing; it lets its maker take that one file for 24 hours. Another
  filter, column or person needs another approval. Until then the file answers 409
  `EXPORT_NEEDS_APPROVAL`, and the page asks for the approval in place.
- **Reports.** A report file needs `data.export` as well as the right to read the report. The page
  still shows the run. A scheduled file for the bank's SFTP server is checked with its owner's
  roles at that moment. Above the limit it is not sent, and the owner is told to ask for approval.
- **Unmasked views.** Every minute `UnmaskedViews` counts the audit log's unmasked entries since
  the start of the bank's day. A user over the limit is named to the supervisors once that day.
  3(a) would stop an operator in the middle of an incident.
- **Limits.** `unmasked_views_per_day` (default 200, 10 to 1,000) and `export_approval_rows`
  (default 10,000, 100 to 50,000) are optional bank settings, so versions approved before stay valid.
- **Columns.** The page remembers each person's columns in their own browser, by name only.

## Consequences

- A role cloned from a read-only one (AUD, EXE) can no longer hold `data.export`: the policy
  refuses such a clone any permission with an action behind it. The standard roles keep it.
- CSA keeps the list on screen and gets no file, as the permission table says.
- A list that grows past the limit between the approval and the download still downloads: the
  approval is for the filters, not for a row count.
- The default of 200 views is ours; the BRD gives no number. The bank should set its own.
