# What is left

Everything set aside on purpose, sorted by who can close it. Remove an entry once it is done.
What was built is in the stage cards (`docs/stages/`), and why in `docs/adr/`.

1. [Code still to write](#1-code-still-to-write): a developer can do it.
2. [The first cluster](#2-the-first-cluster): written and checked here, never run on Kubernetes.
3. [Decisions and people](#3-decisions-and-people): no code can close these.
4. [Not run on the build machine](#4-not-run-on-the-build-machine).
5. [Limits accepted on purpose](#5-limits-accepted-on-purpose).
6. [Reviewing the large changes](#6-reviewing-the-large-changes).

## 1. Code still to write

Each of these needs a cluster to prove, or an answer first.

| ID | What | What it needs |
|---|---|---|
| C1 | **The Vault agent's image.** The injector adds `hashicorp/vault` by tag to every pod with secrets, and the cells', PCI and dashboards' policies refuse an unsigned image from another registry. | Rebuild and sign it like `platform/images/spiffe-helper`, and set `injector.agentImage`. Found with ADR-0091. |
| C2 | **The model bucket and its AWS role** in Terraform. The chart takes the role as `roleArn` (ADR-0091); neither exists yet. | The ML lead names the bucket. |
| C3 | **A database, Kafka and Redis per cell**, as the design asks. Today a cluster has one of each (ADR-0085); a test refuses a second production cell on a cluster until this is done. | Per-cell addresses in the services and Vault roles per cell. Platform lead. |
| C4 | **The database's third copy at the tie-breaker site.** The three copies are in three zones of one site, so losing the site loses the database. | A second site to run on. Platform lead. |
| C5 | **The daily off-site backup, kept 35 days.** The 7-day snapshot schedule is a runbook step (`docs/runbooks/backup-restore.md`). | An off-site store. Platform lead. |
| C6 | **TLS and a password for Redis, and TLS on the Kafka listener** the notification service reads. Network policy is their only guard. | Security lead. |
| C7 | **Payment search by account and by iBURAQ reference** (TX-01). It takes a payment ID, an end-to-end ID or an FPID (ADR-0088). | Who may search by a customer's account; where iBURAQ puts its reference. The phone cannot be searched: FacePal does not hold it. |
| C8 | **RP-26** (Financial Follow-Up Unit) and **RP-27** (PMA activity return). Both answer "not available". | The regulators' file formats, from the compliance officer. |
| C9 | **Recalls in reconciliation.** An accepted recall moves money back with a pacs.004 that nothing reconciles. Deferred by the product owner on 2026-12-18. | Three answers from the pilot bank and iBURAQ: how a return appears in iBURAQ's daily file, how the merchant's bank lists it, and whether its RtrId reaches the payer's bank. |
| C10 | **Card refunds and recalls.** Refunds of card payments are refused. | The acquirer's refund and chargeback interface. |
| C11 | **An adapter for a real acquirer's settlement file.** The format is FacePal's own (ADR-0078); the 4-day settlement delay may change too. | The acquirer's format. |
| C12 | **Operations agents** (Z.3) beyond the daily summary's proposals. | Case-level reads the bank approves, and an ADR. |
| C13 | **The bank's logo** as a setting. | A file store the CSP allows (ADR-0032). |
| C14 | **Malware scanning of files attached to payment notes.** | A scanner chosen by the security lead. |

## 2. The first cluster

None of this has run on Kubernetes. It was checked by rendering, schemas, policy tests and local
runs. Owner: platform lead.

| ID | Check |
|---|---|
| K1 | **Workload identity** (ADR-0052, ADR-0053): the SPIRE chart (0.24) enables its CSI driver; pods start once the helper's `/ready` passes; the helper image runs as uid 65532 and renews the SVID; `require-workload-identity` refuses a Deployment without it. |
| K2 | **Envoy**: Envoy Gateway accepts `platform/edge/manifests/router-mtls.yaml`, Envoy gets `spiffe://<td>/ns/edge/sa/envoy` over SDS, and a request through the edge reaches the router. |
| K3 | **The risk models** (ADR-0054): KServe (0.14) keeps the predictor's native sidecars, its Service sends port 80 to the workload proxy, predictor pods carry `serving.kserve.io/inferenceservice`, and the canary share follows `models.yaml` within a minute. The `fetch-model` step reads the bucket through the network policy, and Kyverno admits the pods with signed images (ADR-0091). Feast is not deployed by this repository. |
| K4 | **The database, Kafka and Redis** (ADR-0085, ADR-0089): each starts; YugabyteDB's build of Debezium accepts the connector settings (only its PostgreSQL build was run); the Kafka node pool, user and connector resources, which were not checked against their schemas; Redis moves to another zone. |
| K5 | **Node groups** (ADR-0082): `system` and `data` were tested against a mocked provider. |
| K6 | **Trino** (ADR-0086): a cell's user sees only its own banks. |
| K7 | **Alerts** (ADR-0055, ADR-0083): the series the rules read exist, and how noisy each threshold is. Tune with evidence, never to silence a page. Consumer lag has no alert. The local Prometheus loads the rules but was not started here. |
| K8 | **Config in pods** (ADR-0056): the edge and pci ApplicationSet, and the generated ConfigMaps mounted in a real pod. |
| K9 | **Load**: 1,000 payments a second in one cell and 2,000 across four (`tests/load/README.md`). Size `WORKER_PARALLELISM` with the connection pool, and replace the design's peak in `facepal:cell_tested_peak_payments_per_second`. Here, 20 a second passes and 25 runs out of CPU. |
| K10 | **Chaos and site loss**: `platform/chaos/run.sh pod\|node\|cell\|site` under load, with the ledger check after. Vault and the iBURAQ simulator were not killed locally. With one copy of each service, about 15% of taps failed while a process was down. |
| K11 | **YugabyteDB**: the drills here ran on PostgreSQL. Latency between the real sites, leader moves and a restore remain; ADR-0003 stays open until then. |
| K12 | **A tap cut off by a failover** is repeated by the terminal or the phone without the cashier starting again. |
| K13 | **Live events** under 2 s at p95 (0.90 s here, ADR-0084). Availability (99.99%) needs production traffic. |
| K14 | **Images**: none was built here; no Docker daemon runs. |
| K15 | **Vault** (ADR-0090): it starts with the certificate from cert-manager; every namespace has the `vault-ca` ConfigMap; an agent signs in over TLS; `kubectl -n observability get externalsecrets` says `SecretSynced` twice. |

## 3. Decisions and people

| ID | What | Owner |
|---|---|---|
| P1 | Review and sign-off of every stage (`.github/CODEOWNERS`); red-zone commits start "SECURITY REVIEW:". | Named reviewers |
| P2 | Choosing and signing the face models, then milestone 2 with real devices (`docs/evidence/milestone-2.md`). | ML lead, legal |
| P3 | Submitting the PMA pack; the founder's letter closes PMA-01. Legal counsel first checks the 16 requirements against the instruction texts. | Founder, legal counsel |
| P4 | Provider contracts with the data-location clause (PMA-05), the legal opinion for providers abroad (PMA-06), the incident deadline and channel (PMA-12), and how long audit logs are kept. | Legal counsel |
| P5 | The Cloud Controls Matrix report (PMA-07). | Security lead |
| P6 | The independent penetration test and retest (`docs/approvals/pentest/scope.md`), and MASVS on real devices. | Security lead |
| P7 | The liveness lab test (`docs/approvals/liveness-lab/test-plan.md`), after P2. | ML lead |
| P8 | The pilot bank's 20 iBURAQ tests, its own security and change approvals, and the BRD acceptance run with its operations and fraud teams. | Head of payments operations |
| P9 | Cards in the pilot or not; if yes, the PCI DSS assessment. | Founder |
| P10 | Site A's hardware, rack and network (`infra/live/production/site-a/README.md`). | Platform lead |
| P11 | Key ceremonies (`docs/golive/key-ceremony.md`). | Security lead, key custodians |
| P12 | The production apply, smoke payment and game day (`docs/golive/`). | Platform lead, head of payments operations |
| P13 | The on-call tool, and loading the pilot's real merchants instead of the simulator's. | Head of payments operations |
| P14 | Risk settings: merchant risk bands, dispute bands, and whether FacePal's hold (2,000.00) comes under the iBURAQ cap (ADR-0048). | Fraud lead |
| P15 | Whether EX-02's retry should re-send a payment the till was told was declined (ADR-0049). | Head of payments operations, pilot bank |
| P16 | Refunds: whether a suspended merchant may refund, and whether a bank's refund on a merchant's behalf fits the merchant agreement. | Pilot bank |
| P17 | The regulator's complaint deadline, if it differs from EX-08's (RP-29). | Compliance officer |
| P18 | The rollout's limits, minimum days and observation period (`ops/pilot/rollout.yaml`), and the launch banks' mix of payments for the load test. | Founder, fraud lead, pilot bank |
| P19 | The staff cohort in the bank's app (`setCohort`), before `sdk.min_version` is raised. | Mobile lead, pilot bank |
| P20 | The bank's written agreement to FacePal's read client for the morning reports; then the client and its secret (ADR-0087). | Security lead, pilot bank |
| P21 | The bank's own pieces: its email relay, and the Keycloak group for each cloned role. | Pilot bank |
| P22 | The pilot itself, a second bank and a new cell. Customer feedback needs the bank's complaint feed. | Founder, pilot bank |
| P23 | The website: a founder photo, a domain (FormSubmit must then be activated again), and the volume thresholds and fixed fees of the plans. | Founder |

## 4. Not run on the build machine

| ID | What | How to run it |
|---|---|---|
| M1 | CI on GitHub, except the Windows and Pages workflows. | Runs once the branch has a pull request. |
| M2 | The iOS SDK's latest strings, and its SwiftUI and UIKit screens. | `make sdk-ios`; macOS for the screens |
| M3 | The Android screen-protection test and the `facepal` library's `setCohort`. | `make sdk-android`, where Robolectric's jars can be downloaded |
| M4 | `terraform init` for the latest checks; the provider registry is blocked here. | `bash scripts/infra.sh` |
| M5 | The Windows scripts on a real Windows 11 machine, `winget` installs and the Go suite on Windows. | `setup.bat -Group all`, `prepare\prepare-all.bat -DryRun`, then `test.bat` |
| M6 | The website in Safari and Firefox; it is tested in Chromium. | By hand |
| M7 | Creating users, role changes and cloned roles against a real Keycloak; `make e2e` drives the rest. | A staging realm |

## 5. Limits accepted on purpose

- **Reports.** RP-12 counts an FPID's latest re-enrolment request only. RP-18 knows removed
  watchlist entries since migration V10, and RP-28 judges breaches since V8.
- **Merchants.** The page lists alerts from the reader's own bank. The risk level follows the
  refund rate; the dispute rate is shown beside it (ADR-0044, ADR-0063).
- **Disputes** (ADR-0063). One per payment, never reopened. The call centre cannot open one. Card
  chargebacks and iBURAQ complaints are recorded, not sent.
- **Notifications.** Chat goes through the bank's relay. No mute per person (ADR-0070).
- **Rollout** (ADR-0060 to ADR-0062). The form changes the share, the groups and the kill switch.
  Phone counts come from the phones and are a gauge, not a control. `listSdkDevices` stays unserved,
  and the SDK's error rate is unmeasured.
- **Masking** follows the policy and is not a setting.
- **Status notices** are a reviewed commit; no alert raises one.
- **The website's applications** are emailed, not stored.
- **The threshold review** checks the SDK's floors; running `make facereader` at a new value is a
  person's step.
- **Deploy order.** The transaction engine before payment requests (ADR-0050). For settings
  versions: risk engine, trust engine and payment requests, then the SDKs (ADR-0062). For disputes:
  the engine, gateway-api and BFF together, then the web console (ADR-0063).

## 6. Reviewing the large changes

These went over the 400-line guide. Start with the ADR, then in this order:

| Change | Review order |
|---|---|
| Money actions (ADR-0047) | Commits 3, 4 and 5 of part 5g in order |
| Load tests (ADR-0051) | `tests/load/lib/plan.js`, `payments.js`, `ledger/`, the scripts, the engine worker |
| Chaos | `platform/chaos/experiments/`, `chaos_test.go`, `rbac/`, the engine gauges, `tests/load/chaos-local.sh` |
| Database drills | `tests/load/dbproxy/`, `tests/load/db-drills.sh`, `docs/runbooks/` |
| Security checks | `docs/security/findings.md`, the fixes, `tests/security/`, the checklists |
| W report | `targets()` and `done_when()` in `scripts/w-report.py`, then `report()`, `tests/evidence/` |
| Workload TLS (ADR-0052, 0053) | `contracts/callers.yaml`, `Callers.kt` against `callers.go`, `WorkloadTls.kt`, `workload.go`, the cell router, `require-workload-identity.yaml`, `router-mtls.yaml` |
| Models behind the proxy (ADR-0054) | `platform/images/workload-proxy/main.go`, `CanarySplit`, `V2RiskModel`, the chart's `_helpers.tpl` |
| Alerts (ADR-0055) | `facepal-alerts.yaml`, `MetricsDefaults`, `PaymentStates`, the runbooks |
| Production layout (ADR-0056) | `scripts/env.sh`, `infra/live/production/`, `scripts/config-maps.py`, `StatusNotices`, `docs/golive/` |
| Pilot tools (ADR-0057, 0058) | `ops/pilot/rollout.yaml`, `pilot_summary.py`, `tenant_ready.py`, `SdkSettings`, the SDKs' `Settings` |
| Rollout on the dashboard (ADR-0059 to 0062) | The contract, `RolloutChanges.kt`, `SdkSettings`, the BFF, the web `Rollout` section |
| Disputes (ADR-0063) | `exception.avsc`, `V16__disputes.sql`, `Exceptions.openDispute`, `stg_disputes` |
| Outbox and data services (ADR-0084, 0085, 0089) | The `outbox_publication` migrations, `platform/data/kafka/`, `databases.sh`, `platform/data/redis/` |
| Lakehouse per cell (ADR-0086) | `scripts/trino-access.py`, `trino-access.yaml`, `lakehouse-cell.hcl.tmpl` |

## Housekeeping

- An empty `/policy` directory was left on the build machine, outside the repository. A safety check
  refused its removal to the coding agent on 2026-12-22, so a person removes it, or it goes with
  the build container.
