# Stage O: Bank connector and enrolment

Status: Built, awaiting review

Goal: The real package a bank installs, replacing the stub from stage L

Depends on: J, L

Build: Go connector: receives verified instructions (JWT, ES256) over mutual TLS, checks the signature with JWKS and its local replay cache, calls the bank orchestrator through an adapter interface, returns results; forwards enrolment registrations and revocations; PKCS#11 to the bank's HSM; signed installer with sandbox and live modes

Tasks:

- [x] O.1 Adapter interface and simulator adapter
- [x] O.2 JWT verification with JWKS, replay cache by jti
- [x] O.3 Enrolment registration and revocation forwarding
- [x] O.4 PKCS#11 to the bank HSM
- [x] O.5 Signed installer with sandbox and live modes

Agent prompt:

```text
Read docs/design/ section 4.10, the Plug and Play scripts in the FacePal design, and docs/stages/O.md. Build connector/ in Go with an Adapter interface for the bank orchestrator and a simulator adapter. Verify JWTs with JWKS from the gateway, reject replays by jti, and sign releases with cosign.
```

Done when:

- [x] facepal-connector install --mode sandbox works on a clean Linux server
- [x] a replayed instruction is refused
- [x] the adapter passes the contract tests against the bank simulator

Human review: Security lead; a pilot bank's architects review the package

What was built and what changed from the plan:

- `connector/` (Go): `facepal-connector`, with the subcommands `install`, `keygen`, `run` and
  `version`. 26 test functions; the SoftHSM and cosign tests are required in CI, never skipped.
  `connector/README.md` is the bank's guide and ships in every release.
- O.1: `adapter.Adapter` (Instruct, Inquire, Cancel) is the seam to the bank's orchestrator.
  - `adapter/rest` is built in.
  - `adapter/adaptertest` holds the shared contract tests. `adapter/rest` passes them against
    the in-process bank and iBURAQ simulators. Five cases:
    - a payment is sent once per key and credited;
    - cancelling a sent payment reports it and never undoes it;
    - a refused payment is declined with a reason;
    - an unknown payment is reported unknown, and cancelling it stops a late copy;
    - a refund returns a credited payment once.
- O.2: strict ES256 verification:
  - FacePal's JWKS, refreshed every 10 min. An unknown `kid` refetches at most every 30 s, and
    a known key is kept while the gateway is down.
  - `iss`, `aud` = the bank, a lifetime of at most 5 min with 30 s skew, and a claims schema
    that refuses unknown claims.
  - Replay cache by `jti` in SQLite: a repeat is `409 INSTRUCTION_REPLAYED` and the bank never
    sees it.
- O.3: the local API on the bank's network:
  - Results are queued on disk and delivered to the new payment-v1 `submitBankResult` until
    FacePal takes them.
  - Enrolments, revocations and switch-offs are forwarded with the caller's Idempotency-Key.
  - Bodies naming face or card fields are refused.
- O.4: `keygen` makes the connector's P-256 key in the HSM (PKCS#11, sensitive, not
  extractable) and prints a CSR. The same HSM-held certificate serves the instruction port and
  calls to FacePal. The PIN file must not be readable by group or world.
- O.5: `install --mode sandbox|live`:
  - It checks everything before writing, and refuses to overwrite a bank's configuration.
  - It writes a hardened systemd unit.
  - Live mode refuses SoftHSM, plain http and any gateway but FacePal's.
  - `connector/release.sh` builds a reproducible archive and signs it with cosign; CI signs
    through a KMS key (`connector-release.yml`).
  - `scripts/test-connector-release.sh` proves four things: the release verifies, a changed
    archive or another key fails, the archive is reproducible, and the unpacked binary installs
    in sandbox mode.
- FacePal's side:
  - The transaction engine signs every bank call as an instruction with `instruction-key-1` in
    the HSM, and posts it over mTLS to the instructed bank's connector (`connector.url` in the
    tenant files).
  - payment-request publishes that key in the JWKS.
  - The cell router routes `submitBankResult` for connector certificates only.
  - The engine takes a result only from the bank it instructed.
  - New contracts: `contracts/connector/` (connector-v1, instruction claims schema).
- Proof:
  - `make e2e` now installs two connectors (sbka, sbkb) with the installer, keys made in
    SoftHSM and certificates from a CA made at test time. They run behind the real cell router
    and an edge stand-in.
  - Every payment, refund, enrolment and revocation of milestones 1 to N goes through them.
  - `TestAReplayedInstructionIsRefused` signs an instruction with FacePal's key in the HSM: the
    bank answers it once, the same token again is refused, a forged signature is refused, and
    a caller without the engine's certificate cannot connect.
  - `TestBankResultsReachTheEngineThroughTheEdge` follows a result from the bank through the
    connector and the edge to the engine, with nothing left queued and no account data or
    tokens in any log.
  - `TestInstallKeygenAndRunOnACleanServer` runs the whole bank path on the built binary.
- Changed from the plan (ADR-0019):
  - A new `jti` for every message, with the idempotency key as its own signed claim; the design
    said `jti` = idempotency key.
  - Releases are signed with a KMS key, so banks verify offline, instead of keylessly.
  - The engine's key is published by payment-request's JWKS.
  - Results reach FacePal through a new payment-v1 operation.
  - The engine's `/internal/v1/bank-results` stays for the simulator (`bank-mode: sim`).
- Open:
  - Adapters for real orchestrators (ISO 20022 XML, vendor APIs).
  - Vault PKI roles for the engine's client certificate.
  - Egress from the cluster to banks' connectors.
  - A rotation runbook for the instruction key.
  - A pilot bank's architects review the package.
