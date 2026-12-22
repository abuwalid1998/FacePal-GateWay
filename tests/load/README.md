# tests/load: load tests (stages S and W)

| File | What it is |
|------|------------|
| `payments.js` | Payments under load (stage W, W.1, ADR-0051): in-store, online and refund scenarios with the targets of design 4.12 as thresholds |
| `lib/phone.js`, `lib/plan.js` | The scripted phone (enrolment, ES256 approval, device proof) and the run plan, on WebCrypto only, so the same files run in k6 and Node. `make test-load-lib` |
| `ledger/` | After a run: no payment lost or doubled, money conserved (Go; `go test ./tests/load/...`) |
| `run-payments.sh` | Runs `payments.js` against every service as a local process (the e2e stack), then the ledger check |
| `risk-engine.js`, `run-risk.sh` | The risk engine alone (stage S, `make load-risk`) |

## Scenarios

`RATE` is payments a second over all three; `MIX` splits it (default `70,25,5`, an assumption until
the launch banks give a forecast, ADR-0051).

| Scenario | Flow | Measures |
|----------|------|----------|
| `in_store` | POS `createPaymentRequest`, the phone reads and approves it through the edge (device proof, ES256 approval), the POS polls the payment until `APPROVED` | `tap_to_approved` (the phone's read to the POS seeing APPROVED, median under 6 s), `gateway_work` (the three calls' time, p95 under 300 ms) |
| `online` | merchant-v1 request, the phone approves, the merchant long-polls the result | as above |
| `refunds` | an in-store payment, then a full refund through merchant-v1 | `refund_accept` |

A step-up (403 `STEP_UP_REQUIRED`) is answered once, as the SDK does, and counted in `step_ups`.
`tap_to_approved` does not include the face check on the phone (stages P and R measure that).

Phones are made in k6's `setup()`: one per load customer, enrolled through the payer bank's
connector with a sandbox attestation, so the test runs only against synthetic banks. Each phone
pays at most twice in 10 minutes (the risk engine adds points from the third, ADR-0051), so a run
of `RATE` for `DURATION` needs `RATE × min(DURATION, 600 s) / 2` phones; the bank simulator makes
the payers with `LOAD_CUSTOMERS`.

Every virtual user holds a copy of the phones, so k6 starts 8 per payment a second up front and
allows at most `VUS_PER_RATE` (default 15). A run that runs out of them drops iterations, and
`dropped_iterations` above zero fails it: a run that did not reach its rate cannot pass.

## Locally

```bash
RATE=10 DURATION=2m tests/load/run-payments.sh
```

It starts the e2e stack (`tests/e2e/run.sh` with `E2E_STACK_CMD`), runs k6, waits for every payment
to end, runs `ledger check` and writes to `OUT` (default `docs/evidence/W/load-local-r<RATE>/`):
`k6-summary.json`, `k6.txt`, `ledger.json`, `risk-engine-metrics.txt` and `run.txt` (the machine).
All ~25 processes share one machine, so the rates reached say what the code does, not what a cell
does. On 4 CPUs, 20 a second passes and 25 runs out of CPU (ADR-0051, As built). `WORKER_PARALLELISM`
sets how many due payments each engine replica drives at once (default 8).

### Live events on the dashboard

```bash
E2E_KAFKA_HOME=<kafka 3.9> E2E_DEBEZIUM_DIR=<debezium postgres plug-in> tests/load/run-payments.sh
```

With both set, the stack also runs Kafka and the cluster's own outbox connectors
(`tests/load/live-bus.sh`), and `ledger live` times each event from the engine to the dashboard's
stream into `live.json` (target: p95 under 2 s, ADR-0084). In staging, run `ledger live` with
`-cookie-file` holding a signed-in session's cookie.

### Database drills

```bash
make db-drills
```

`DRILLS="restore failover" make db-drills` runs only those. `tests/load/run-db-drills.sh` starts the stack with PostgreSQL behind a small TCP proxy
(`tests/load/dbproxy`) and WAL archiving, then `db-drills.sh` runs three drills under load, each
with the ledger check, into `docs/evidence/W/db-drills-local/`:

- **Latency:** the proxy adds 0, 1, 2 and 5 ms to every database round trip; `latency.tsv` shows
  the round trip it really held, what that costs gateway work and tap to Approved, and how many
  round trips gateway work waits for one after another. This is the local half of the latency
  test ADR-0003 waits for.
- **Restore:** a base backup, a named restore point taken under load, and a restore of a copy to
  that point; the payments committed before the mark must all be there (`restore/restore.txt`).
- **Failover:** a synchronous standby; the primary is killed with `kill -9` under load, the
  standby promoted and the proxy pointed at it; no committed payment may be lost and payments must
  be approved again within 5 minutes (`failover/failover.txt`).

PostgreSQL stands in for YugabyteDB here: the drills prove the services survive a database that
is slow, restored or switched, not YugabyteDB itself. The YugabyteDB drills are in
`docs/runbooks/site-failover.md` and `docs/runbooks/backup-restore.md`.

## In staging

Run `payments.js` from a load generator next to the edge, against the sandbox tenants:

```bash
k6 run -e RATE=2000 -e DURATION=30m -e EDGE_ONLY=1 -e LOAD_CUSTOMERS=600000 \
  -e PHONE_URL=https://api.<env> -e POS_URL=https://pos.<env> -e ENGINE_URL=https://pos.<env> \
  -e MERCHANT_URL=https://merchant.<env> -e ENROL_URL=https://<connector local address> \
  -e TERMINAL_CERT=terminal.crt -e TERMINAL_KEY=terminal.key -e MERCHANT_TOKEN=<sandbox client token> \
  --summary-export k6-summary.json tests/load/payments.js
```

At these rates one k6 cannot hold every phone: split the run over load generators, each with a
share of `RATE` and its own slice of customers (`CUSTOMER_OFFSET`, `LOAD_CUSTOMERS`).
`EDGE_ONLY=1` sends no router headers: the POS uses its terminal certificate and the merchant its
OAuth token, issued for the sandbox merchant at test time. 1,000 a second on one cell is the peak
test (`RATE=1000` with the sandbox tenants of that cell). Then `go run ./tests/load/ledger check`
against the cell's engine database and the bank simulator, as `in-stack-payments.sh` does.
