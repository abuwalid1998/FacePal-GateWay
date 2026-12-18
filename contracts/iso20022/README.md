# ISO 20022 mapping notes

FacePal never sends ISO 20022 to iBURAQ itself: the customer's bank does. These notes fix how
FacePal's fields map into the bank's messages so the bank connector, simulators, the dashboard's
message trail and reconciliation all agree. Versions follow the CBPR+/iBURAQ usage the pilot
bank confirms; until then the samples use the versions below. Samples in `samples/` are
synthetic.

## pacs.008.001.08: customer credit transfer (bank A to iBURAQ)

| FacePal field | ISO 20022 element | Notes |
|---------------|-------------------|-------|
| end_to_end_id | `CdtTrfTxInf/PmtId/EndToEndId` | `FPL…`, max 35 |
| payment_id | `CdtTrfTxInf/PmtId/TxId` | |
| amount, currency | `CdtTrfTxInf/IntrBkSttlmAmt` with `@Ccy` | decimal string, two digits |
| debtor (customer) | `Dbtr/Nm`, `DbtrAcct/Id/IBAN` or `Prxy/Id` (alias) | resolved by bank A from `fpid_bank_ref`; FacePal never sees it |
| bank A | `DbtrAgt/FinInstnId/BICFI` | |
| merchant | `Cdtr/Nm`, `CdtrAcct/Id/IBAN` | from the merchant registry |
| bank B | `CdtrAgt/FinInstnId/BICFI` | |
| order_reference, merchant, terminal | `RmtInf/Ustrd` | `FACEPAL <order> <merchant>/<terminal>` |
| purpose | `Purp/Cd` = `GDDS` | goods |
| settlement time | `GrpHdr/CreDtTm`, `IntrBkSttlmDt` | UTC |

## pacs.002.001.10: payment status report (iBURAQ to bank A)

| Meaning | Element | Values |
|---------|---------|--------|
| Which payment | `TxInfAndSts/OrgnlEndToEndId` | |
| Outcome | `TxInfAndSts/TxSts` | `ACSC` credited (→ CREDITED), `RJCT` rejected (→ REJECTED), `PDNG` pending (stays UNKNOWN) |
| Why | `TxInfAndSts/StsRsnInf/Rsn/Cd` | `AC04` closed account, `AC06` blocked, `AM04` insufficient funds, `AM02` over limit, `AB05` timeout at creditor, `DUPL` duplicate |

## pacs.028.001.03: status request (bank A to iBURAQ)

Sent at 10, 30 and 60 seconds after pacs.008 when no pacs.002 has arrived (BR-01, BR-02).
`TxInf/OrgnlEndToEndId` identifies the payment; the answer is a pacs.002.

## camt.056.001.08: recall request (bank A to bank B through iBURAQ)

Within 3 days of the payment (BR-05). `Undrlyg/TxInf/OrgnlEndToEndId`,
`CxlRsnInf/Rsn/Cd` (`DUPL`, `FRAD`, `TECH`, `CUST`, `AM09` wrong amount).
FacePal asks the payer's bank for it with the instruction `act: recall` (ADR-0047):
`original_end_to_end_id` is `OrgnlEndToEndId` and `reason_code` is `CxlRsnInf/Rsn/Cd`. Asking
again with the same `idempotency_key` returns the answer once the camt.029 has come.

## camt.029.001.09: resolution of investigation (answer to a recall)

`CxlDtls/TxInfAndSts/CxlStsId` = `ACCR` accepted (bank B returns the money as a new credit) or
`RJCR` rejected, with `CxlStsRsnInf/Rsn/Cd` (e.g. `NOAS` no answer from the merchant,
`CUST` merchant refused). The connector answers `ACCEPTED` for `ACCR` and `REJECTED` with the
reason for `RJCR`.

## Reconciliation file (iBURAQ at 00:00)

The format is set by iBURAQ. The simulator writes CSV with one row per settled transaction:
`end_to_end_id,tx_id,debtor_bic,creditor_bic,amount,currency,status,reason,settled_at`
(`status` ACSC or RJCT; `reason` the reject code). Each participant's file covers one business
day; services/reconciliation keeps the rows where the bank is the debtor (ADR-0034).
Stage V maps the real format when the pilot bank provides it.
