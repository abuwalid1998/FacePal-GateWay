# ADR-0035: The bank's connector forwards the iBURAQ file and the bank's records, uploaded in parts

Status: Accepted (stage V part 2)
Deciders: solution architect, security lead (connector, contracts and edge are red zones)
Related: ADR-0019 (connector), ADR-0034 (reconciliation), design 4.4, 4.10 and Flow G, BR-12,
stage V

## Context
ADR-0034 built reconciliation in the cell, with files arriving on an internal endpoint. In
production the two files come from the bank: iBURAQ delivers its reconciliation file to each
participant (the bank's file transfer drops it on the bank's network), and the bank's payment
core knows which FacePal transfers it booked. Design 4.4 says the connector forwards both.

A file for a busy day is large: a million transfers are about 120 MB in iBURAQ's format. The
edge gives each request 35 seconds (`requestTimeout`), and a bank's link to FacePal is not
always fast. One big request would fail whole and start again from zero.

## Decisions

### 1. Three payment-v1 operations, for the bank's connector only
- `createReconciliationFile` `POST /v1/reconciliation-files`: business date, source (`iburaq`
  or `bank`), size and SHA-256 of the whole file. FacePal answers with a file ID (`rcf_`), the
  part size and the number of parts. A repeat with the same Idempotency-Key and body returns
  the same file.
- `uploadReconciliationFilePart` `PUT /v1/reconciliation-files/{fileId}/parts/{partNumber}`:
  the part's bytes, with `Content-Digest: sha-256=:<base64>:` (RFC 9530). Every part is the
  part size except the last. The same bytes again change nothing; other bytes are refused
  (`PART_CONFLICT`).
- `completeReconciliationFile` `POST /v1/reconciliation-files/{fileId}/completion`: FacePal
  joins the parts, checks size and SHA-256 against the creation, and loads the file exactly as
  ADR-0034 does (strict parsing, one transaction). The run starts once both files are in.

The cell router serves them to the mTLS caller class only (the connector's HSM-held
certificate), like `submitBankResult`; a bank's OAuth client and the phone are refused. The
service checks `X-FacePal-Caller: mtls` again. The bank is the caller's tenant: a bank can
only send files for itself.

Rejected: one `PUT` of the whole file (fails whole past the edge timeout); a pre-signed
object store URL (a second path into FacePal that bypasses the edge, the router's tenant
binding and its audit); a streaming protocol such as tus (a dependency on both sides for
what three plain operations do).

### 2. Part size 1 MiB, parts kept in the cell's database until completion
Parts are rows (`recon_upload_parts`, `bytea`) in reconciliation's own database, so any replica
can take any part and completion works after a restart. 1 MiB keeps each row well under
YugabyteDB's recommended value size. Uploads expire after 24 hours; expired and completed
parts are deleted. The largest file is 512 MiB (512 parts), as in ADR-0034.

### 3. The connector reads, spools and forwards
- The iBURAQ file is read from `reconciliation.iburaq_dir` as `iburaq-recon-<date>.csv`, where
  the bank's file transfer leaves it. The connector does not change it: FacePal keeps the
  bank's own rows only (debtor BIC).
- The bank's records come through the adapter: an optional `adapter.Records` interface
  (`Records(ctx, date, bic)`), so existing adapters still build. The REST adapter calls the
  orchestrator's `GET /v1/reconciliation/records/{date}?bic=` (CSV
  `end_to_end_id,amount,currency,status,booked_at`). `adaptertest.Run` checks it when the
  adapter has it: a credited payment is BOOKED.
- Each file is spooled into `data_dir` (0600) while its SHA-256 is worked out, then sent part
  by part over the same mutual TLS client as results. Each call is retried four times on no
  answer or a 5xx. Keys are fixed by content: `rcf-<date>-<source>-<sha prefix>` creates,
  `rcp-<file>-<n>` sends a part, `rcc-<file>` completes, so a retry after a crash never makes a
  second file.
- Forwarded files are remembered in SQLite (`recon_forwarded`). Every day at
  `reconciliation.daily_at` (bank's time zone, default 02:00 UTC) the connector forwards
  yesterday's two files if not done; a missing iBURAQ file is retried every five minutes. The
  bank can forward now with `POST /local/v1/reconciliation-files` (connector-v1), which
  answers with FacePal's answer.
- Logs carry the date, source, size, parts and status. Never a row: the files hold IDs and
  amounts only, but they are the bank's records.

Rejected: the connector parsing and filtering the files. FacePal must parse strictly anyway,
and one parser is one place to get right.

### 4. Card payments are left out of this match
A payment on the card rail (ADR-0025) settles through the merchant's acquirer and the card
scheme; it never crosses iBURAQ and is not in the bank's account debits. The engine's export
for reconciliation lists account payments only (`payments.rail = 'bank'`), so a card payment is
never reported as missing from iBURAQ. Card settlement is matched against the acquirer's files
later (not built yet; noted in the stage V write-up).

Rejected: exporting card payments and teaching the matcher to skip them. The matcher would need
to know rails, and the engine already knows which payments iBURAQ can confirm.

## Consequences
- payment-v1 gains three operations (additive; no version change), connector-v1 one local
  operation and a configuration section. `platform/edge/generated/httproutes.yaml` is
  regenerated.
- The REST reference orchestrator API (sim/bank) gains the records endpoint: transfers the
  bank debited, BOOKED or REJECTED, with the time.
- `make e2e` now runs a real end of day: both connectors forward both files through the edge,
  reconciliation runs, and the milestone payment is FINAL.
- Security review: connector (a new outbound flow with bank data), contracts and the cell
  router's policy.
