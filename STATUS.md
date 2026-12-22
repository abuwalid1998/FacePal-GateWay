# FacePal: where we are and where to start again

Everything is committed and pushed to the one branch **`claude/great-ritchie-7fjfbh`**. No pull
request has been opened and nothing is merged into the default branch. Last updated 2026-12-22.

Read this file first when work resumes, then [CLAUDE.md](CLAUDE.md), then
[docs/stages/skipped.md](docs/stages/skipped.md). To hand the work to a coding agent, paste the
prompt in [RESUME_PROMPT.md](RESUME_PROMPT.md).

## 1. Where we are

All 26 stages are built as far as code can take them on one machine. Nothing has run on a
Kubernetes cluster, no real phone has paid, and no reviewer has signed a stage. Milestone 1 (a
sandbox payment end to end, `make e2e`) passes; milestone 2 needs people and devices.

| Stage | Name | State |
|---|---|---|
| A to T | Architecture, tooling, contracts, local stack, infrastructure, security, edge, service template, simulators, trust engine, FPID vault, transaction engine, merchant API, notifications, bank connector, phone SDK, POS and checkout, FaceReader, risk engine and ML, card tokens | Built, awaiting review |
| U | Bank dashboard | Every module built, and 30 of the 32 reports; the acceptance run with a pilot bank is left |
| V | Reconciliation | Built, card settlement included; milestone 2 still to run |
| W | Hardening | Built and measured locally ([report](docs/evidence/W-report.md)); its staging runs are left |
| X | Approvals | Drafted; approvals and outside tests are with people |
| Y | Production | Built; key ceremonies, the production apply, smoke payment and game day are for people |
| Z | Pilot and scale | Tools built; the pilot is for people |

Every stage card in `docs/stages/` ends with a write-up of what was built. Decisions are in
`docs/adr/` (0001 to 0092).

### The last work done: the skipped parts (ADR-0069 to ADR-0092)

- **Dashboard**: reports as PDF and Excel, schedules and a report builder; the bank's calendar in
  service levels; alerts for held payments and expiring certificates; quiet hours; client IP and
  before and after values in the audit log; integration settings forms; watched accounts; the
  message trail and signature evidence on a payment; list exports; payment search by FPID.
- **Payments**: card payments reconciled against the acquirer's settlement.
- **Platform**: YugabyteDB, Kafka and Redis for the cluster, with failover through Sentinel; a
  certificate for Vault that every client checks; the monitoring secrets filled from Vault;
  the risk models under the same admission policies as the services; a signed Vault agent image; outbox
  connectors that work with Debezium; shared node groups; alerts for the data services; each cell
  reads only its own banks in the lakehouse; a read client for the pilot's morning reports.
- **Evidence**: the chaos and database drills again over mutual TLS; live events measured at 0.90 s
  at p95 (target 2 s).

Last test results, all passing: Kotlin 896 (transaction engine 291, dashboard BFF 189, risk engine
89, FPID vault 72, trust engine 63, payment requests 42, reconciliation 40, merchant API 19,
libraries 91), 44 Go packages with the race detector, web dashboard 208 unit and 97 browser, e2e 23
with the card-number scan clean, risk model 44, reports, policies, contracts, the Windows scripts 24
and the website. [skipped.md](docs/stages/skipped.md#4-not-run-on-the-build-machine) lists what
could not run here.

## 2. Where to start again

1. **Review** the stages (`.github/CODEOWNERS`), starting with the "SECURITY REVIEW:" commits.
   skipped.md section 6 gives an order for the large ones.
2. **A staging cluster**: skipped.md section 2 lists every check for its first day. Then fill the
   staging column of the [W report](docs/evidence/W-report.md): copy each run's outputs under
   `docs/evidence/W/` and run `make w-report`.
3. **Milestone 2**: [docs/evidence/milestone-2.md](docs/evidence/milestone-2.md), once the face
   models are chosen and signed.
4. **The code still to write**: skipped.md section 1. Most of it waits for the cluster or for an
   answer from the pilot bank, the acquirer or a regulator.

## 3. Waiting on people, not code

skipped.md section 3 lists each decision, approval and outside test with its owner. CI has not run
on GitHub except for the Windows and Pages workflows; the rest runs once the branch has a pull
request.

## 4. How to resume in a fresh session

Check out the branch, then read the commands in [CLAUDE.md](CLAUDE.md).

```bash
git fetch origin claude/great-ritchie-7fjfbh && git checkout claude/great-ritchie-7fjfbh
```

What the build machine used (JDK 21, Go 1.24, Node 22, Python 3.13) and the tools the tests look
for on PATH or through variables:

| Tool | Version used | Needed by |
|---|---|---|
| `vault` (`VAULT_BIN`) | 1.18.3 | Kotlin services that encrypt (FPID vault, transaction engine, dashboard BFF) |
| `opa` (`OPA_BIN`, `FACEPAL_REQUIRE_OPA=1` in CI) | 1.4.2 | Dashboard BFF tests, `scripts/policies.sh` |
| `oasdiff` | main | Breaking-change check on `contracts/` |
| `terraform`, `helm`, `kyverno`, `cosign` | 1.9.8, 3.16, 1.13.2, 2.4.1 | `infra/` and `platform/` checks |
| PostgreSQL binaries | 16 | Kotlin service tests (embedded) |
| `redis-server` (`FACEPAL_REQUIRE_REDIS=1`) | 7 | Trust engine and risk engine tests |
| Swift | 6.0.3 (toolchain from download.swift.org) | `make sdk-ios` |
| Android SDK (`ANDROID_HOME`) | | `make sdk-android`, `make pos` |
| `k6` | 1.4.2 | `make load`, `make chaos-drill`, `make db-drills`, `make load-risk` |
| PyYAML and pytest | | `make test-evidence`, `scripts/*.py` |

Working notes from the build:

- Kotlin: run `./gradlew :services:<name>:ktlintFormat` on its own first, then
  `ktlintCheck` and `test` together; lines are at most 140 characters.
- In MockMvc's Kotlin DSL pass the request block as `dsl = { ... }`; passed positionally it
  becomes a URI variable and the Idempotency-Key header is lost.
- gateway-api: after adding an owner, regenerate `operations.json` with
  `go test ./services/gateway-api -run TestOperationsAreCurrent -update`.
- web/dashboard: format new files with `npx prettier --print-width 180`; don't reformat files
  you did not create. Never run `playwright install`; the browser is already on the machine.
- SDK strings: edit `sdk/strings/facepal-strings.json`, then `python3 scripts/sdk-strings.py`.
