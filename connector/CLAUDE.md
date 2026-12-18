# connector/ (red zone: security lead; a pilot bank's architects review the package)

The package a bank installs beside its payment core (stage O, design 4.10, ADR-0019). Bank-facing
guide: README.md, which ships in every release.

- `cmd/facepal-connector`: `install`, `keygen` (HSM key and CSR), `run`, `version`.
- `adapter/`: the seam to the bank's orchestrator. `rest` is built in. Every adapter must pass
  `adaptertest.Run`; `rest` runs it against sim/bank and sim/iburaq.
- `internal/verify`: strict ES256 JWT and JWKS. The claims must match
  contracts/connector/instruction-claims.schema.json; a test verifies the contract's example.
- `internal/store`: SQLite (0700 directory) holding the replay cache by `jti`, the result queue
  and which reconciliation files FacePal has loaded.
- `internal/server`: the instruction port (mTLS, FacePal's engine only), the local API, and
  result delivery to payment-v1 `submitBankResult`. `reconciliation.go` (ADR-0035): iBURAQ's
  file from `reconciliation.iburaq_dir` and the bank's records from `adapter.Records`, spooled
  into `data_dir/spool` and sent to payment-v1's reconciliation files in parts, daily at
  `reconciliation.daily_at` or now through `POST /local/v1/reconciliation-files`.
- Acts (`internal/verify/instruction.go`): `instruct`, `inquire`, `cancel` and, since ADR-0047,
  `recall` (original end-to-end ID, a reason DUPL, FRAD, TECH, CUST or AM09, no money or account
  fields). A recall reaches only an adapter that implements the optional `Recaller`; others
  answer DECLINED/NARR. Asking again with the same idempotency key returns the camt.029 answer.
- `internal/hsm`: PKCS#11 via crypto11. Keys are made sensitive and not extractable. The PIN
  file must not be readable by group or world.
- `internal/config`, `internal/install`: strict YAML with sandbox and live modes, and the
  installer and systemd unit.
- `release.sh`: reproducible archive, cosign signature. Keys are a KMS reference in CI and
  generated at test time; never commit one.

Rules:
- Never let an instruction reach the adapter before signature, claims, idempotency header and
  `jti` are checked.
- Never log tokens, account references, IBANs, the PIN or bodies, nor a row of a reconciliation file.
- Live mode never accepts SoftHSM, plain http or another gateway.
- A change to claims or endpoints changes contracts/connector/ and needs an ADR.

Commands: `FACEPAL_REQUIRE_SOFTHSM=1 go test -race ./connector/...` (needs softhsm2).
`./scripts/test-connector-release.sh` needs cosign. `make e2e` installs and runs two connectors.
