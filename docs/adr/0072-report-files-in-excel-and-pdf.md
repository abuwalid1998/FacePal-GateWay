# ADR-0072: Reports as Excel and PDF, made by the dashboard's own service

Date: 2026-12-22. Status: accepted. Stage U, part 5h.

## Context

The BRD wants every report "in Arabic or English, as PDF, Excel or CSV", the watermark on every
page or sheet (RP-F3), and for regulatory reports a hash that matches the delivered file (RP-F4).
Until now a run had a CSV; a PDF was whatever the browser printed, with no hash.

## Options

1. Where the files are made: (a) in the BFF; (b) in the browser; (c) in a rendering service.
2. When: (a) at the first download, then kept; (b) at every download; (c) all six with every run.
3. Excel: (a) written directly, six small XML files in a zip; (b) Apache POI.
4. PDF: (a) PDFBox with ICU4J for Arabic; (b) headless Chromium; (c) a commercial library.

## Decision

1(a), 2(a), 3(a), 4(a).

- `GET /api/reports/runs/{id}/file?format=csv|xlsx|pdf&lang=en|ar`. The CSV is still made with the
  run. The others are made from the stored rows, never fetched again, and kept in `report_files`
  with their SHA-256, so each download is the same bytes and `X-Content-SHA256` always matches. The
  runtime role may insert and delete there, not update. They go when the run goes.
- Names, headings and the watermark are the dashboard's own texts. `node scripts/report-labels.mjs`
  writes them to the BFF; a test fails when the two differ.
- Excel: text cells are inline strings, so nothing is ever a formula. A plain number of at most 15
  digits is a number cell, copied digit for digit; a longer one stays text, as Excel would round it.
  The watermark is in the sheet twice and at the foot of every printed page.
- PDF: A4 landscape, title, headings and watermark on every page, long cells wrap. DejaVu Sans is
  embedded (its licence is beside it in `resources/fonts`). Arabic letters are joined and ordered
  by ICU; the columns of an Arabic report run from the right. Over 20,000 rows is refused with
  `TOO_MANY_ROWS_FOR_PDF`; Excel and CSV go to 100,000.
- The audit log's `report.download` says which format was taken.

## Options rejected

- 1(b): the hash would be of a file the bank's service never saw. 1(c): one more service that sees
  every report, for work that takes under a second.
- 2(b): PDFs carry a file ID and dates, so two downloads would not have one hash. 2(c): most would
  never be opened.
- 3(b): 15 MB of code that can also read and run what we never write. 4(b): a browser in the
  payment platform's cluster. 4(c): a licence per bank.

## Consequences

- Two new libraries in the BFF: PDFBox 3 and ICU4J.
- Excel shows an amount with the reader's own separators; its value is the number in the file.
- A new column needs its label in `i18n.ts` and the script run once more.
