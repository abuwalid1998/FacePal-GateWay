# services/token-service (PCI segment; red zone for crypto/: security lead)

The token service (component 13, stage T, ADR-0025). It runs alone in the `pci` namespace and
is the only FacePal service that talks to the card schemes and the acquirers. Contract:
`contracts/openapi/token-v1.yaml`; acquirers: `contracts/pci/card-acquiring-v1.yaml`.

- Cards: `POST /internal/v1/cards` passes the issuer's push-provisioning payload to VTS or MDES
  and keeps the scheme's token reference only encrypted (Transit key `token-service`, context
  = `card_ref`), plus its Transit HMAC (`scheme_ref_mac`) so a scheme notification can find the
  card. The payload is never stored or logged; only its hash is in the idempotency fingerprint.
- Card numbers, a token's digits and cryptograms never reach a row, a log or an error message.
  A token's digits exist only in memory, for one authorisation. Idempotency keys are stored:
  callers must not put card data in them. `TestVisaCardLifecycle` and
  `TestMastercardAndDeclines` scan this service's database and logs with `libs/go/dlp`, as
  `tests/dlp` does for every service after `make e2e`.
- Card instructions are the engine's card rail (ADR-0025, 4(b)), answering like a bank:
  `202 SENT` when the acquirer approved (then `CREDITED` posted, retried, to
  `CARD_RESULTS_URL`: the engine in the card holder's bank's cell, `{cell}` from the tenant
  file), `200 DECLINED` with `CARD_DECLINED:<ISO 8583 code>`, `CARD_SUSPENDED`,
  `CARD_DELETED`, `CARD_EXPIRED`, `CARD_NOT_ACCEPTED` or `CARD_REFUND_NOT_SUPPORTED`, and `503`
  when nothing is known.
- The payment ID is the authorisation ID at the acquirer. An attempt that may have reached the
  acquirer is asked about (GET) before another is made; a cancellation reverses at the acquirer
  and answers `CANCELLED` only once the reversal is confirmed (`CANCELLING` blocks new attempts).
- `settlement.go` (ADR-0078): one bank's lines of the acquirers' daily settlement files, for
  reconciliation. Every acquirer must answer; a line never names a card.
- One attempt at a time per instruction (`lease_until`); background work (reports, scheme
  deletions) claims rows by moving their due time forward, so replicas can run together.
- Unlinking marks the card `DELETED` at once; the scheme deletion is retried with backoff until
  it succeeds. A card a scheme deactivated stays deleted.
- Secrets come from files the Vault agent renders (`VTS_API_KEY_FILE`, `VTS_SHARED_SECRET_FILE`,
  `MDES_SIGNING_KEY_FILE`, mutual TLS `SCHEME_*`/`ACQUIRER_*` files); never from variables.
- Deployed once per site, alone in `pci` (`deploy-pci/values.yaml`, ApplicationSet `pci`), not
  per cell: never add a `deploy/` folder, or the services ApplicationSet puts it in every cell.
  Its NetworkPolicy admits only the cells' FPID vault, transaction engine and reconciliation.

Commands: `go test ./services/token-service/` (PostgreSQL and a dev Vault; set `VAULT_BIN` if
`vault` is not on PATH). The card simulator (`sim/cards`) plays both schemes and the acquirer.
