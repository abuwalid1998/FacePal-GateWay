# Stage W evidence report

Written by `scripts/w-report.py` from the outputs in [docs/evidence/W/](W/); do not edit it by
hand. After a new run, `make w-report` rewrites it and the charts, and `make test` fails while
they are out of date (ADR-0051, W.5).

Every figure says where it was measured, as ADR-0051 decided:

- **Local**: one container with 4 CPUs and 15 GB, every service as a local process with
  PostgreSQL, the simulators and k6 on the same machine. It shows what the code does.
- **Staging**: four cells on Kubernetes in two sites and a tie-breaker, YugabyteDB across the
  three locations. It shows what the platform does. No staging run has been made yet, so every
  staging cell below says "Not run yet".

## Where stage W stands

| Done when | Local | Staging | State |
|---|---|---|---|
| Service level objectives met at 2,000 payments per second | Not yet: met at 20/s on one machine; 2,000/s is a staging run | Not run yet | Open |
| Site failover with no lost payment and recovery under 5 minutes | Database failover: 601 of 601 credited, first payment 0.2 s after the kill. A site needs staging | Not run yet | Open |
| No open critical or high findings | None open | - | Done |

Stage W is not done. On one machine at 20 payments a second the code meets every target
that can be measured there, and no payment was lost or doubled in any run that finished: every load run, the chaos drill and both database drills balanced their ledger. The 2,000 a second and site-loss items need staging,
and no high or critical finding is still open.

## Results against the targets of solution design 4.12

| Target | Value | Local result | Where | Local | Staging |
|---|---|---|---|---|---|
| Availability | 99.99% monthly | Needs a month of production traffic; one machine cannot show it | - | Not measured | Not run yet |
| Risk decision | p95 < 100 ms | p95 20.7 ms at 20/s (risk engine's own timer) | [load-local-r20](W/load-local-r20/) | Met | Not run yet |
| Gateway work per payment | p95 < 300 ms | p95 196.1 ms at 20/s; 868.6 ms at 25/s, where the machine runs out of CPU | [load-local-r20](W/load-local-r20/) | Met at 20/s | Not run yet |
| Tap to Approved | median < 6 s | median 1.05 s at 20/s (p95 1.50 s) | [load-local-r20](W/load-local-r20/) | Met | Not run yet |
| Unknown iBURAQ status resolved | 99% within 60 s | 100.00% of 90 within 60 s, slowest 1 s, under the chaos drill | [chaos-local](W/chaos-local/) | Met | Not run yet |
| Throughput | 2,000/s across 4 cells; 1,000/s per cell | 20/s on one 4-CPU machine passes every threshold; 25/s does not | [load-local-r20](W/load-local-r20/) | Not measured at the target rate | Not run yet |
| RPO | 0 | Restore: 0 of 1,621 payments missing or different. Failover: 0 of 601 lost | [restore](W/db-drills-local/restore/), [failover](W/db-drills-local/failover/) | Met | Not run yet |
| RTO | < 5 min | First payment credited 0.2 s after the primary was killed (PostgreSQL standby, not a site) | [failover](W/db-drills-local/failover/) | Met | Not run yet |
| Live event display | < 2 s p95 | No stage W run reads the dashboard's live events | - | Not measured | Not run yet |

## Load (W.1)

k6 runs the in-store, online and refund scenarios at a constant arrival rate (in-store/online/refunds 70/25/5).
After each run the ledger check proves that every accepted payment is final and that the bank
simulator's balances moved by exactly the credits less the refunds.

![Gateway work p95 by payment rate](W/charts/load-gateway-work.svg)

![Tap to Approved median by payment rate](W/charts/load-tap-to-approved.svg)

| Run | Rate | Engine worker | Credited | Dropped | Gateway work ms (med / p95 / p99) | Tap to Approved (med / p95) | Risk p95 | k6 thresholds crossed |
|---|---|---|---|---|---|---|---|---|
| [load-local-r10](W/load-local-r10/) | 10/s | one row at a time | 1,203 of 1,203 | 0 | 59.2 / 111.5 / 149.4 | 1.07 s / 1.49 s | 17.6 ms | none |
| [load-local-r20](W/load-local-r20/) | 20/s | 8 rows at once | 2,402 of 2,402 | 0 | 54.5 / 196.1 / 258.8 | 1.05 s / 1.50 s | 20.7 ms | none |
| [load-local-r25-sequential-worker](W/load-local-r25-sequential-worker/) | 25/s | one row at a time | 2,741 of 2,741 | 261 | 91.2 / 294.5 / 509.9 | 6.14 s / 36.23 s | 26.0 ms | `tap_to_approved med<6000` |
| [load-local-r25-worker4](W/load-local-r25-worker4/) | 25/s | 4 rows at once | 2,996 of 2,996 | 6 | 71.1 / 759.6 / 1130.3 | 1.27 s / 4.73 s | 19.8 ms | `dropped_iterations count==0`, `gateway_work p(95)<300` |
| [load-local-r25](W/load-local-r25/) | 25/s | 8 rows at once | 2,995 of 2,995 | 7 | 65.0 / 868.6 / 1336.6 | 1.16 s / 2.94 s | 19.8 ms | `dropped_iterations count==0`, `gateway_work p(95)<300` |
| [load-local-r50](W/load-local-r50/) | 50/s | - | no summary: see NOTE.md | - | - | - | - | run killed |

- 20 a second is the highest local rate that crosses no threshold. Above it the machine
  runs out of CPU: gateway work p95 passes 300 ms whatever the worker setting, while the money
  stays right.
- The run with the worker driving one row at a time is the reason for the parallel worker
  (ADR-0051, As built): its tap to Approved median crossed 6 s.
- At 50 a second the dev Vault timed out and k6 was killed for memory; there is no summary to
  report (`load-local-r50/NOTE.md`).
- Not run yet in staging: 1,000 a second in one cell and 2,000 a second across four.

## Failure (W.2)

Locally, `tests/load/run-chaos.sh` kills one process at a time under load for 5 s and restarts
it, and arms iBURAQ to drop the accept for every 10th payer so status inquiries run through the
failures. The LitmusChaos experiments for pod, node, cell and site loss in `platform/chaos/`
are for staging: not run yet.

![Seconds from kill to ready, per component](W/charts/chaos-recovery.svg)

| Measure | Result |
|---|---|
| Payments accepted and credited | 1,534 of 1,534, ledger balanced |
| Taps not approved while a process was down | 258 of 1,792 (14.4%); no money moved for them |
| Unknown iBURAQ statuses resolved within 60 s | 100.00% of 90, slowest 1 s |
| Gateway work (med / p95 / p99) | 59.2 / 131.7 / 7,859.8 ms |
| Tap to Approved (med / p95) | 1.06 s / 10.61 s |

Where measured: [chaos-local](W/chaos-local/). The taps refused while a process restarts are the
price of one replica per service locally; the service chart runs at least two
(`platform/charts/facepal-service/values.yaml`).

## Database drills (W.3)

Local drills run against PostgreSQL behind `tests/load/dbproxy`, which adds a round-trip delay
or switches to a promoted standby. The three-location YugabyteDB measurement, which closes
ADR-0003's open point on synchronous replication, is not run yet in staging.

![Gateway work as each database round trip gets slower](W/charts/db-latency.svg)

| Round trip added | Round trips in series | Gateway work ms (med / p95) | Tap to Approved (med / p95) | Payments | Ledger | Gateway target |
|---|---|---|---|---|---|---|
| +0.00 ms | - | 74.1 / 129.8 | 0.93 s / 1.49 s | 302 | ok | Met |
| +1.21 ms | 39 | 120.6 / 149.1 | 1.02 s / 1.53 s | 302 | ok | Met |
| +2.21 ms | 43 | 168.4 / 205.8 | 1.17 s / 1.61 s | 302 | ok | Met |
| +5.23 ms | 81 | 495.5 / 675.9 | 1.89 s / 2.68 s | 302 | ok | Not met |

- **Restore to a named point** ([restore](W/db-drills-local/restore/)): 1,621 payments restored of 1,621 live at the mark; 0 differ from the live database and 0 made in the 2 s before the mark are missing. Restore took 0.6 s from a 143 MB base backup, under load (601 of 601 credited, ledger balanced).
- **Failover** ([failover](W/db-drills-local/failover/)): synchronous standby (`sync`), primary killed with `kill -9`, switched after 0.1 s, first payment credited 0.2 s after the kill (target 5 minutes). 601 of 601 credited, ledger balanced; 1 tap was refused because its request was on the killed connection.

## Security (W.4)

| Checklist | Test | Manual | Not applicable | Finding | Withdrawn | Total |
|---|---|---|---|---|---|---|
| OWASP ASVS 4.0.3 | 145 | 93 | 29 | 11 | 8 | 286 |
| OWASP MASVS 2.1 | 18 | 2 | 1 | 3 | 0 | 24 |

Stack checks against the running local services: 8 passed, 0 failed
([security-local](W/security-local/go-test.txt)). Findings
([register](../security/findings.md)):

| Severity | Open | Fixed | Accepted |
|---|---|---|---|
| Critical | 0 | 0 | 0 |
| High | 0 | 2 | 0 |
| Medium | 4 | 4 | 0 |
| Low | 3 | 3 | 1 |

Open findings:

| ID | Severity | Finding |
|---|---|---|
| W4-08 | Medium | Mutual TLS does not check certificate revocation |
| W4-09 | Low | The bank realm's local passwords lack a breached-password list, strength meter and pepper; OTP seeds are not in the HSM |
| W4-10 | Low | Go services do not check the request Content-Type; ISO 20022 files are not checked against the XSD |
| W4-13 | Medium | The SDKs rely on platform attestation and have no in-app tamper, debugger or hooking checks |
| W4-15 | Medium | Envoy reaches the cell router in plain HTTP inside the edge |
| W4-16 | Medium | The risk engine calls its models and feature store in the ml namespace without workload identity |
| W4-17 | Low | The BFF reaches Keycloak with a client secret, not mutual TLS |

A penetration test of staging and MASVS checks on real devices are not run yet.
