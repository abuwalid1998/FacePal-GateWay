# Stage W: Hardening: load, failure and security tests

Status: Built locally, not done: the staging runs are open (see the end of this card and [skipped.md](skipped.md)); finding W4-07 (High) is fixed

Goal: Evidence that the targets hold under load and when things break

Depends on: V

Build: k6 load tests to 2,000 payments per second across four cells; LitmusChaos experiments (pod, node, cell and site loss); failover drill between sites; backup restore drill; latency test between the three database locations; internal security tests (OWASP ASVS level 3 for the APIs, MASVS for the SDK); threat model review; fixes for everything found

Tasks:

- [x] W.1 k6 scenarios to 2,000 payments per second
- [x] W.2 LitmusChaos experiments
- [x] W.3 Failover and backup restore drills
- [x] W.4 ASVS level 3 and MASVS tests
- [x] W.5 docs/evidence/W-report.md

Agent prompt:

```text
Read docs/design/ section 4.12 and docs/stages/W.md. Write tests/load with k6 scenarios for the in-store flow, the online flow and refunds at the target rates. Write LitmusChaos experiments for each failure listed. Produce a report in docs/evidence/W-report.md with charts and every result against its target.
```

Done when:

- [ ] Service level objectives met at 2,000 payments per second
- [ ] site failover with no lost payment and recovery under 5 minutes
- [x] no open critical or high findings

Human review: Platform lead, security lead, solution architect

What was built and what changed from the plan:

Built in seven parts. The decision is ADR-0051: every scenario, experiment and drill runs here
scaled down against the real services, and again in staging at the target rates with the same
files. The evidence report, [docs/evidence/W-report.md](../evidence/W-report.md), says where each
figure was measured and never extrapolates. The tasks are ticked because their code is built;
the "done when" items are not, because they need staging; the one about findings is met since
W4-07 was fixed in part 5b.

- Part 1 (ADR-0051): the scripted phone for k6, `tests/load/lib/phone.js`. It enrols, signs
  approvals with ES256, proves the device, uses decimal-string amounts and Idempotency-Keys, and
  runs on WebCrypto only, so the same file runs in k6 and in Node's unit tests. The bank
  simulator gained a load population (`sim/seed` `LoadPopulation`, `LOAD_CUSTOMERS`): synthetic
  payers a run cannot empty.
- Part 2: `tests/load/payments.js`, three constant-arrival-rate scenarios (in store, online,
  refunds) split by `MIX`, with the 4.12 targets as thresholds. After each run the ledger check
  (`tests/load/ledger`) proves every accepted payment ended once and the bank simulator's money
  moved by exactly the credits less the refunds. `make load` runs it against the e2e stack.
  - The engine's worker now drives due rows on virtual threads, at most `WORKER_PARALLELISM`
    (default 8) at once. At 25 a second the median tap to Approved went from 6.1 s to 1.15 s.
- Part 3: LitmusChaos experiments for pod, node, cell and site loss in `platform/chaos/`, with
  probes on approval success, p95, unknown statuses resolved within 60 s and none left unknown.
  `platform/chaos/run.sh` applies one at a time; Argo CD installs Litmus only on clusters
  registered with `CHAOS=allowed`, never production, and never syncs an experiment. The engine
  publishes `facepal_payments_in_state` and `facepal_payments_oldest_unknown_seconds` for the
  probes. Locally, `make chaos-drill` kills and restarts seven processes under load.
- Part 4: database drills (`make db-drills`) through `tests/load/dbproxy`, a TCP proxy in front of
  PostgreSQL: latency at +0, 1, 2 and 5 ms a round trip, a restore to a named point, and a failover
  to a synchronous standby after `kill -9` of the primary. Runbooks for the staging drills are in
  `docs/runbooks/`.
- Part 5: OWASP ASVS 4.0.3 level 3 (286 requirements) and MASVS 2.1 (24 controls) as checklists in
  `docs/security/`, each answered by a named test, a manual check or "not applicable", and
  checked by `tests/security/checklist_test.go`. Eight stack checks probe the running services
  from outside (`make security`). The threat model was reviewed per trust boundary
  (`docs/security/threat-model.md`). Findings W4-01 to W4-14: 8 fixed (among them body size
  limits, nosniff, the connector's cipher suites, screen capture in the Android SDK), 5 open,
  1 accepted.
- Part 6: `scripts/w-report.py` writes the evidence report and its charts from the outputs, and
  `make test-evidence` fails in CI while the report is out of date.
- Part 7: these docs.
- Part 5b (ADR-0052), five sub-parts, fixes W4-07: every service serves its API over mutual TLS
  with its SPIFFE SVID and answers only the callers `contracts/callers.yaml` names; `make e2e`
  runs that way; the service chart, SPIRE and the Kyverno policy `require-workload-identity`
  turn it on in clusters. Of the three hops it did not cover, W4-15 (Envoy to the router) is
  fixed by ADR-0053: Envoy presents its own SVID and the router answers Envoy only. W4-16 (the
  risk engine to the ml namespace) is fixed by ADR-0054: the models run behind a workload-TLS
  proxy as KServe RawDeployment, and the risk engine sends the canary its share itself. W4-17
  (the BFF to Keycloak) is open.

Local results (one machine, 4 CPUs, 15 GB, every service and k6 on it):

| Target (design 4.12) | Local result |
|---|---|
| Risk decision p95 < 100 ms | 20.7 ms at 20 a second |
| Gateway work p95 < 300 ms | 196 ms at 20 a second; 760 to 870 ms at 25, out of CPU |
| Tap to Approved median < 6 s | 1.05 s at 20 a second |
| Unknown iBURAQ status resolved 99% within 60 s | 100% of 90 under the chaos drill, slowest 1 s |
| RPO 0 | Nothing lost in the restore (1,621 payments) or the failover (601) |
| RTO < 5 min | First payment credited 0.2 s after the primary was killed (a database, not a site) |
| 2,000 a second, availability, live event display | Not measured here |

No payment was lost or doubled in any run that finished. Gateway work waits for about 40
database round trips in series: at +2.2 ms a round trip its p95 is 206 ms, at +5.2 ms it is
676 ms. That figure is the input ADR-0003's open point on synchronous replication needs from the
real three locations.

Changed from the plan:

- The load ran at 10 to 25 payments a second, not 2,000: one machine cannot show cells or sites,
  and extrapolated numbers are not evidence (ADR-0051). The same script takes `RATE` in staging.
- The local chaos drill kills processes; the Litmus experiments are written for staging but have
  not run on a cluster.
- The database drills ran on PostgreSQL, not YugabyteDB, which the platform does not deploy yet.
- Security checks probe the stack with Go tests rather than a scanner; a scanner and a pen test
  are for staging (ADR-0051, As built).

Not done yet ([skipped.md](skipped.md), stage W items 1 to 18):

- **The staging column**: 1,000 a second in one cell and 2,000 across four, the four Litmus
  experiments, the site failover and backup restore runbooks, and the three-location database
  latency.
- **Workload identity on a cluster**: part 5b is proved by `make e2e` and by rendering the charts
  against the policies; SPIRE, its CSI driver and the rebuilt spiffe-helper image have not run on
  a cluster here.
- **Two targets with no measurement**: availability needs production traffic; live event display
  needs a probe from the engine to the dashboard's live list.
- **Not run here**: the Android screen-protection test (Robolectric's jar is on a host the proxy
  refuses) and MASVS on real devices.
