# ADR-0081: Notes and files on a payment

Date: 2026-12-22. Status: accepted. Stage U.

## Context

TX-07 ("Should"): notes and attachments on a payment, visible to permitted roles; notes are
timestamped and cannot be edited after 15 minutes. It was neither built nor listed. A note is free
text about a customer's payment, so it may name the customer, and a file may hold anything.

## Options

1. Where: (a) the bank's own dashboard database; (b) the transaction engine, through the gateway.
2. Who: (a) everyone who sees Transactions; (b) roles that also see the customer unmasked.
3. Files: (a) any type; (b) PDF and plain text; (c) none.
4. The 15 minutes: (a) the application; (b) the application and the database.

## Decision

1(a), 2(b), 3(b), 4(b).

- Notes stay with the bank: FacePal's cell has no use for them. Table `payment_notes`, with
  `payment_attachments` for at most one file each (V12).
- OPS, SUP, FRA, FRM, CMP and CSA read and write them. Other roles get 403 and see no section.
- The author may correct the text for 15 minutes. A trigger refuses any later change, any change
  of the author, payment or time, and every delete, whatever login asks.
- A file is a PDF or UTF-8 text of up to 1 MB, checked by its content. Pictures are refused: one
  could show a face. It is served as a download with `nosniff`, never opened in the page.
- A note or text file holding 13 to 19 digits with a card number's check digit is refused.
- The audit log says that a note was added, corrected or its file taken, never what it says.
- At most 50 notes on a payment. An Idempotency-Key makes a repeated request one note.

## Consequences

- A PDF is not read, so it could hold a picture, a card number or harmful content. The bank's own
  scanner on its workstations is the check; a scanner on upload needs one the bank runs.
- Notes are kept as long as the database is. The bank's record-keeping rule decides when old ones
  are archived, by someone with the migration login.
