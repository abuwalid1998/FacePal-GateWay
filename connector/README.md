# FacePal bank connector

The package a bank installs beside its payment core (design 4.10, stage O, ADR-0019). FacePal
never holds the bank's money or its customers' accounts. The connector receives FacePal's signed
payment instructions, checks them, and passes them to the bank's own payment orchestrator. It
also carries the bank's results, enrolments and revocations back to FacePal.

```text
FacePal transaction engine ──mTLS, signed JWT──▶ connector :8443 ──adapter──▶ bank orchestrator
                                                     │  ▲
                 FacePal gateway ◀──mTLS (HSM key)───┘  └── bank network :8080 (results, enrolments)
```

## Check a release

Releases are signed with FacePal's release key, which lives in a cloud KMS. Verify before installing:

```bash
cosign verify-blob --key facepal-release.pub --bundle facepal-connector-1.0.0-linux-amd64.tar.gz.bundle facepal-connector-1.0.0-linux-amd64.tar.gz
```

The bundle carries the transparency-log entry, so verification also works offline.

## Install (Linux, systemd)

```bash
tar -xzf facepal-connector-1.0.0-linux-amd64.tar.gz
sudo ./facepal-connector-1.0.0-linux-amd64/facepal-connector install --bank-id sbka --mode sandbox --hsm-slot 0 --orchestrator-url http://core.bank.internal:8085
```

The installer checks everything before it writes anything, then creates:

| Path | Mode | What |
|---|---|---|
| `/opt/facepal-connector/bin/facepal-connector` | 0755 | the binary |
| `/etc/facepal-connector/connector.yaml` | 0640 root:facepal-connector | configuration (unknown keys are refused) |
| `/etc/facepal-connector/hsm-pin` | 0400 facepal-connector | the HSM user PIN; you place it |
| `/var/lib/facepal-connector/` | 0700 facepal-connector | replay cache and result queue (SQLite) |
| `/etc/systemd/system/facepal-connector.service` | 0644 | hardened unit: read-only system, no new privileges |

It refuses to overwrite an existing configuration unless you pass `--force`.

Then:

1. Place the HSM user PIN in `/etc/facepal-connector/hsm-pin`.
2. Run `facepal-connector keygen --config /etc/facepal-connector/connector.yaml --dns connector.bank.example`. This makes the connector's key inside the HSM, where it is sensitive and cannot be extracted, and prints a certificate request. Running it again reuses the key.
3. Send the request to FacePal. Put the certificate FacePal returns in `connector.crt`, and FacePal's CA in `facepal-ca.crt`.
4. Run `systemctl enable --now facepal-connector`.

### Modes

| | sandbox | live |
|---|---|---|
| gateway | `https://sandbox-api.facepal.example` | `https://api.facepal.example` only |
| orchestrator, JWKS | http allowed | https only |
| HSM | SoftHSM allowed (default module) | the bank's HSM; `--hsm-library` required, SoftHSM refused |
| certificate subject | `connector.<bank>.sandbox.facepal.test` by default | `--subject` required |

## What it accepts

- **Instructions** (`POST /v1/instructions` on the mTLS port).
  - The body is a compact ES256 JWT, `typ` `facepal-instruction+jwt`, signed by FacePal's engine.
  - The connector checks five things:
    - the signature, against FacePal's JWKS (refreshed every 10 minutes; a known key is kept while the gateway is down);
    - issuer `facepal`;
    - audience = this bank;
    - lifetime at most 5 minutes, allowing 30 s of clock skew;
    - the caller's certificate CN is in `tls.facepal_clients`.
  - Each `jti` is accepted once. A replay gets `409 INSTRUCTION_REPLAYED`, and the bank never sees it.
  - FacePal retries with a new `jti` and the same `idempotency_key`, which the orchestrator receives as its `Idempotency-Key`.
  - The act is `instruct` (a payment or a refund), `inquire`, `cancel` or `recall` (ADR-0047). A recall names only the original transfer and an ISO 20022 reason (`DUPL`, `FRAD`, `TECH`, `CUST` or `AM09`); the orchestrator asks the creditor's bank with camt.056 and answers `SENT`, `ACCEPTED`, `REJECTED` or `DECLINED`. FacePal asks again with the same key until the answer is final.
- **Heartbeat** (`GET /healthz` on the same port, same certificate check): FacePal asks every 30 seconds whether the connector is up. Give FacePal `https://<your ingress>/healthz` as the health URL.
- **On the bank network** (`listen.local`):
  - `POST /local/v1/results`: the orchestrator's final answer. It is queued on disk and delivered to FacePal until FacePal confirms.
  - `POST /local/v1/enrolments`, `POST /local/v1/devices/{id}/revocations` and `DELETE /local/v1/fpids/{id}`: forwarded to FacePal with the caller's `Idempotency-Key`.
  - A body naming face images, templates, embeddings, card numbers or card security codes is refused with `400 FORBIDDEN_FIELD`.
  - `POST /local/v1/reconciliation-files` with `{"business_date", "source"}`: forward one day's reconciliation file now (see below).
- **Management** (`listen.management`): `GET /healthz`, and `GET /readyz`, which reports the version and the count of pending results.

## Reconciliation files

FacePal reconciles each business date against two files from the bank (ADR-0035). Turn it on with
`install --reconciliation-bic <BIC> --iburaq-dir <directory>`, or in `connector.yaml`:

```yaml
reconciliation:
  bic: SBKAPS22                       # the bank's own BIC
  iburaq_dir: /var/spool/iburaq       # where your file transfer leaves iburaq-recon-<date>.csv
  daily_at: "02:00"                   # optional; forward yesterday's files from this time
  time_zone: UTC                      # optional; FacePal's reconciliation day for your bank
```

- **iBURAQ's file** is sent as iBURAQ delivered it. FacePal keeps only the rows where your bank is the debtor.
- **The bank's records** come from the orchestrator through the adapter (`adapter.Records`): the FacePal transfers the bank debited that date, as `end_to_end_id,amount,currency,status,booked_at`, status `BOOKED` or `REJECTED`. The `rest` adapter calls `GET /v1/reconciliation/records/{date}?bic=`.
- Each day at `daily_at` the connector forwards yesterday's two files, unless FacePal already has them. A file that is not there yet is tried again every five minutes.
- Files are copied into `data_dir/spool` (mode 0600) and sent to FacePal in 1 MiB parts over the same mutual TLS link as results; a lost part is sent again, never the whole file.
- `POST /local/v1/reconciliation-files` forwards a file now and answers with FacePal's answer. FacePal refuses a bad line with `400 INVALID_FILE` and the line number, and a different file for a date it has already reconciled with `409 FILE_ALREADY_RECONCILED`.
- The logs name the date, source, size and parts, never a row.

## Adapters

`adapter.Adapter` is the seam to the bank's orchestrator. Built in: `rest`, for orchestrators with a JSON instruction API like FacePal's bank simulators.

A bank-specific adapter must pass the shared contract tests in `connector/adapter/adaptertest`, as `adapter/rest` does against FacePal's bank simulators:

```go
adaptertest.Run(t, adaptertest.Env{Adapter: myAdapter, ...})
```

An adapter that also implements `adapter.Records` (the bank's records for reconciliation) is
checked for that too: a credited payment must be listed as `BOOKED`.
An adapter that implements `adapter.Recaller` is checked for recalls: one answer per key, money
returned once. Without it the connector answers every recall `DECLINED` with reason `NARR`, and the
dashboard shows that the bank cannot recall. The `rest` adapter calls
`POST /v1/instructions/{payment_id}/recalls` with `{"original_end_to_end_id", "reason_code"}`.
An adapter that implements `adapter.Messages` lists a payment's ISO 20022 messages for the bank's
dashboard, byte for byte (ADR-0075). FacePal asks with `POST /v1/messages` and keeps no copy; without
it the connector answers 501 and the dashboard says the bank does not list them. The `rest` adapter
calls `GET /v1/instructions/{payment_id}/messages`.

## Logs

Logs are JSON with trace IDs. They never contain tokens, signatures, account references, the PIN or the instruction itself.
