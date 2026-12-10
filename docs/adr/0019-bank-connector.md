# ADR-0019: Bank connector: signed instructions, HSM-held identity and signed releases

- Status: proposed (solution architect and security lead: red zone; a pilot bank's architects review the package)
- Date: 2026-12-10
- Deciders: solution architect, security lead, backend lead
- Stage: O

## Context
Stage O replaces the stage L stub (`SimBankConnector`, ADR-0016) with the package a bank
installs beside its payment core. Design 4.10 gives the job:
- receive verified instructions (JWT, ES256) over mutual TLS;
- check them against FacePal's JWKS and a local replay cache;
- call the bank's orchestrator through an adapter;
- return results, and forward enrolments and revocations;
- use PKCS#11 to the bank's HSM;
- ship as a signed installer with sandbox and live modes.

Nothing defined the instruction's claims or the connector's API. FacePal had no endpoint for a
bank to report a result through the edge; the simulator called the engine in-cell. Design
4.5 also says "jti = idempotency key", but the engine retries the same operation with the same
key, and a connector that refuses a repeated `jti` would refuse those retries.

## Options considered
1. Who reaches whom: (a) the connector polls FacePal for work; (b) FacePal's engine calls the
   connector, and the connector calls FacePal's gateway for results and enrolments.
2. Replay and retries: (a) `jti` = idempotency key, repeats answered from a cache of answers;
   (b) a new `jti` per message, refused when seen again, with the idempotency key as a separate
   claim that the orchestrator deduplicates on.
3. Where the connector keeps state: (a) the bank's database; (b) an embedded SQLite file in
   a 0700 directory.
4. The connector's identity: (a) a key file; (b) a key made inside the bank's HSM via PKCS#11,
   sensitive and not extractable, for both its server and its client certificate.
5. Release signing: (a) keyless (Sigstore OIDC, as for images, ADR-0006); (b) a FacePal
   release key in the cloud KMS, so banks verify with a public key, offline if they must.
6. Where the JWKS gets the engine's key: (a) the engine serves its own JWKS; (b) payment-request's
   `getJwks` publishes extra aliases from the same HSM.

## Decision
1b. The design's direction: a bank opens one inbound port to FacePal's engine only, and one
   outbound path to FacePal's gateway.
2b. Every message gets a new random `jti` (≥ 16 characters). A connector accepts each once, for
   the token's life, in its replay cache: a repeat is `409 INSTRUCTION_REPLAYED` and never
   reaches the bank. Retries keep the engine's fixed keys (`ins-`, `inq-<n>-`, `cxl-`, `rfi-`,
   `rfq-`, `rfc-`) in the signed `idempotency_key`, which the orchestrator receives as its
   `Idempotency-Key`. This departs from design 4.5's "jti = idempotency key". With (a), a
   stolen token could be replayed while its answer was cached, and the cache would hold
   answers.
3b. One file, `MaxOpenConns 1`, WAL mode. It holds the replay cache (purged hourly after
   expiry) and the result queue. The bank needs no schema and gives FacePal no database access.
4b. `facepal-connector keygen` makes a P-256 key in the HSM (crypto11) and prints a CSR. FacePal
   signs it; the same certificate serves the instruction port and calls to the gateway. The PIN
   is a file of mode 0400 or tighter; the connector refuses one that is group- or world-readable.
5b. A bank's server may have no route to Sigstore's services. `connector/release.sh` builds a
   reproducible archive (fixed order, owners, times; `gzip -n`) and runs `cosign sign-blob`.
   CI signs through a KMS key the workflow never holds (`connector-release.yml`, a protected
   environment). The bundle carries the transparency-log entry, so verification works offline.
6b. One JWKS for the world to trust, at the gateway's `/.well-known/jwks.json`, as payment-v1
   already promised ("links and bank instructions"). payment-request lists
   `published-key-aliases` (default `instruction-key-1`). It looks a missing alias up again
   at most every 5 s, reloading the PKCS#11 key store (`Pkcs11Token.reload`), because the key
   may be created after it starts.

Also decided:
- Instruction format:
  - JWT, ES256; header exactly `alg`, `kid`, `typ` = `facepal-instruction+jwt`. The connector
    parses it strictly: canonical base64url, no duplicate JSON keys, unknown claims refused.
  - Claims follow `contracts/connector/instruction-claims.schema.json`.
  - `iss` must be `facepal`; `aud` must be the bank; `exp − iat` ≤ 5 min, with 30 s of skew.
    The engine uses 2 min.
  - A payment names the payer's account token (`fpid_bank_ref`, never an IBAN) and the
    merchant's account. A refund names only `original_end_to_end_id` (ADR-0017).
  - An inquiry or cancellation carries no transfer.
  - The `Idempotency-Key` header repeats the signed key, so every write carries one. A mismatch
    is refused before the `jti` is spent.
- Connector API (`contracts/connector/connector-v1.yaml`, outside `openapi/` because FacePal
  does not route it). Instructions use the mTLS listener, whose client CN must be in
  `facepal_clients` (default `transaction-engine.facepal.internal`).
  - Answers:
    - 200: the bank's answer;
    - 404: unknown instruction;
    - 401: invalid;
    - 403: not FacePal's engine;
    - 502: the orchestrator refused;
    - 503: keys, orchestrator or store unavailable.
  - The engine reads only 2xx and 404. Anything else says nothing about the money, so it asks
    again later; it never declines on a connector error.
  - The local listener on the bank's network takes:
    - `POST /local/v1/results`, queued and delivered to FacePal until FacePal confirms;
    - enrolments, revocations and switch-offs, forwarded with the caller's Idempotency-Key.
  - Bodies naming face or card fields are refused (`FORBIDDEN_FIELD`), with the same list as
    the contract tests.
- Results:
  - The connector delivers each one to the new payment-v1 `submitBankResult`
    (`POST /v1/bank-results`, owner transaction-engine), with Idempotency-Key
    `res-` + sha256(result)[:16].
  - It retries with backoff 2ⁿ s, capped at 60 s. 2xx, 400, 404, 409 and 422 end delivery.
  - The cell router allows the operation for mTLS callers only: not OAuth, not the phone.
  - The engine accepts the result only from the instructed bank: the payer's bank for a
    payment, the merchant's bank for a refund. Any other bank gets 404, which does not reveal
    that the payment exists. `/internal/v1/bank-results` stays for the simulator.
- JWKS on the connector:
  - Refreshed every 10 minutes. An unknown `kid` refetches at most every 30 s.
  - A known key is kept while the gateway is unreachable.
  - Only EC P-256 public keys are kept.
- The engine:
  - `bank-mode: connector` (default) or `sim` (tests).
  - Connector addresses come from `connector.url` in each tenant file, which must be https.
    `CONNECTOR_URLS` overrides them per bank for local runs.
  - The client certificate comes from PEM files rendered by Vault PKI.
  - The instruction key is `instruction-key-1` in the HSM, looked up on first use. If it is
    missing, bank calls fail as unavailable, so payments wait instead of the engine refusing
    to start.
- Modes:
  - Sandbox allows http for the orchestrator and the JWKS, and SoftHSM.
  - Live requires https, the gateway `https://api.facepal.example`, a vendor PKCS#11 module
    (SoftHSM refused), and an explicit certificate subject.
- Installer: `facepal-connector install` checks everything before writing anything. It writes:
  - the binary;
  - the config, 0640 root:facepal-connector, strict (unknown keys refused);
  - the data directory, 0700, owned by the service user;
  - a hardened systemd unit: read-only system, no new privileges, the data directory the only
    writable path.

  It refuses to overwrite a configuration without `--force`.

## Consequences
- A bank runs one more service with an HSM session. FacePal must operate a connector CA and
  sign each bank's CSR, and keep the tenant files' `connector.url` and `mtls_subjects` in step.
- The engine needs a client certificate (Vault PKI) and the instruction key in each site's HSM.
  The key ceremony now covers `instruction-key-1` as well as the link keys.
- payment-request reads a key it does not use. Both services need the same HSM partition.
- Banks need cosign, or another Sigstore verifier, to check a release.

## Follow-ups
- Adapters for real orchestrators (ISO 20022 XML, vendor APIs) with the shared contract tests.
- Vault PKI roles for the engine's client certificate. Network policy egress to banks' connectors.
- Rotation runbook for `instruction-key-1` (publish the new key before signing with it).
