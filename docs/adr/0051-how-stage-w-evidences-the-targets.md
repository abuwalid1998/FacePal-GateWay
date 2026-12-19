# ADR-0051: How stage W evidences the targets: the same code here and in staging

- Status: accepted
- Date: 2026-12-18
- Deciders: platform lead (load, chaos, drills), security lead (ASVS, MASVS, threat model),
  solution architect (targets, payment mix)
- Stage: W (W.1 to W.5)

## Context
Stage W must show that the targets of docs/design/solution-design.md 4.12 hold under load and
when things break: 2,000 payments a second across four cells (1,000 a second peak in one), gateway
work p95 under 300 ms, risk decisions p95 under 100 ms, tap to Approved median under 6 s, unknown
iBURAQ statuses resolved 99% within 60 s, RPO 0 and RTO under 5 minutes, with LitmusChaos
experiments for pod, node, cell and site loss, a failover drill, a backup restore drill, a latency
test between the three database locations (the open point on synchronous replication, ADR-0003),
OWASP ASVS level 3 for the APIs and MASVS for the SDK.

Those numbers belong to the production shape: four cells on Kubernetes in two sites and a
tie-breaker, YugabyteDB across the three locations, the bank connectors and iBURAQ's sandbox. The
development machine that builds this repository is one 4-CPU container with every service as a
local process (tests/e2e/run.sh): no Kubernetes, no second site, no YugabyteDB cluster. A result
measured there says what the code does, not what the platform does.

## Options considered

| | Option | For | Against |
|---|---|---|---|
| A | Write the scenarios, experiments and drills, and run them only in staging | Results are the real ones | Nothing is proved until staging exists; scripts that never ran are usually broken |
| B | Run everything locally and report those figures against the targets | Evidence now | One machine cannot show 2,000 a second, cell or site loss; the report would mislead |
| C | The same code in two tiers: every scenario, experiment and drill runs here scaled down, against the real services, and its results are recorded as local; the same files run in staging at the target rates, and the report keeps a staging column that says "not run" until they do | The code is proved to work before staging; every figure says where it was measured; nothing is invented | Two columns to keep; W's done-when stays open until staging runs |
| D | Measure locally and extrapolate to four cells | One column | Extrapolated numbers are not evidence |

## Decision
Option C.

- **Load (W.1).** k6, as the stage card names it. One script, `tests/load/payments.js`, with three
  open-model scenarios (constant arrival rate): in-store (POS request, phone approval), online
  (merchant-v1 request, phone approval, long-poll result) and refunds (merchant-v1 refunds of
  earlier payments). The design gives no channel split, so the default mix is an assumption to
  replace with the launch banks' forecast: 70% in-store, 25% online, 5% refunds (`MIX`); `RATE` is
  the total. Phones are made in `setup()` from the shared library
  `tests/load/lib/phone.js` (unit-tested under Node) and enrol with sandbox attestations, so the
  test runs only against sandbox tenants. Each phone pays at most twice in 10 minutes
  (`fleetSize`), under the risk engine's velocity rule, so the load measures the platform and not
  fraud scoring. The payers are the bank simulator's synthetic population (`LOAD_CUSTOMERS`,
  `sim/seed` `LoadPopulation`). Phones reach FacePal through the edge with device proofs; the POS
  and merchant calls go as the router forwards them (locally) or through the edge with the
  terminal's and merchant's credentials (staging).
- **Targets in k6.** Thresholds are the 4.12 targets; `tap_to_approved` is from the phone's
  approval to the POS seeing APPROVED; gateway work is the FacePal calls' server time. After the
  run, a ledger check proves no payment was lost or doubled: every request k6 saw accepted is
  final in the engine, and the bank simulator's balances moved by exactly the sum of credits less
  refunds.
- **Chaos (W.2).** LitmusChaos experiments in `platform/chaos/` (pod, node, cell and site loss),
  each with steady-state probes on the same SLOs, run in staging while the load runs. Locally a
  drill kills and restarts processes under load (as the e2e already kills the engine) and the
  ledger check must still pass.
- **Drills (W.3).** Failover and backup restore runbooks with scripts for staging; locally a
  PostgreSQL base backup and point-in-time restore under load, timed, with the ledger check, and a
  latency proxy in front of the database that shows what each round trip between locations costs a
  payment. The real three-location measurement in staging closes ADR-0003's open point.
- **Security (W.4).** ASVS 4.0.3 level 3 (APIs) and MASVS 2 (SDK) as checklists in
  `docs/security/`, each requirement mapped to an automated test, a manual check or "not
  applicable" with the reason. Automated checks run against the local stack. Findings are kept in
  `docs/security/findings.md` with a severity; critical and high are fixed in W.
- **Report (W.5).** `docs/evidence/W-report.md`, charts made from the k6 and drill outputs by a
  script, every result against its target with where it was measured. A target not yet measured
  in staging says so.

## Consequences
- The stage card's done-when ("SLOs met at 2,000 a second", "site failover with no lost payment
  under 5 minutes") can only be ticked from the staging column; the local column proves the code
  and finds the bottlenecks first.
- Load-test payers and their accounts exist only in the bank simulator, and sandbox attestations
  only for synthetic banks: the load scripts cannot run against a live bank.
- The phone library repeats the e2e phone in JavaScript; a change to the approval or device proof
  format changes both (the unit tests check the signatures as the server does).
- Revisit when staging exists: run the staging column, then record ADR-0003's replication decision.

## As built
- **Engine worker drives due rows side by side (W.1).** At 25 a second locally, gateway work met
  its target and no payment was lost, but tap to Approved had a median of 6.1 s (p90 34 s): the
  engine's worker moved every approved payment on one at a time, each waiting for its bank call.
  Options: (a) more worker replicas only, (b) drive the bank call straight from the hand-over
  request, (c) drive each tick's due rows on virtual threads, at most `WORKER_PARALLELISM`
  (default 8) at once. Chosen: (c). Rows are already claimed with `FOR UPDATE SKIP LOCKED` and a
  transaction is held only around plan and apply, never across the bank call, so parallel drives
  are as safe as parallel replicas (the engine's chaos test still passes); (a) needs pods to buy
  what threads give, and (b) puts the bank call on the request path that the hand-over answers
  quickly. The default stays under the 10-connection pool so API requests still get connections.
  After the change the same 25 a second had a median of 1.15 s.
- **Local results (4 CPUs, 15 GB, every service and k6 on one machine).** 20 a second passes
  every threshold (`load-local-r20/`: gateway work p95 196 ms, tap to Approved median 1.04 s,
  2,402 of 2,402 credited, ledger balanced). At 25 a second the money is still right but gateway
  work p95 is 760–870 ms with the worker at 8 or 4 rows (`load-local-r25/`,
  `load-local-r25-worker4/`): the machine is out of CPU, and the worker's setting does not change
  it. At 50 a second the dev Vault's transit calls timed out (FPID vault 500s) and k6 was killed
  for memory, since each virtual user holds a copy of every phone (`load-local-r50/NOTE.md`).
  k6 now starts 8 virtual users per payment a second, allows at most 15 (`VUS_PER_RATE`), and
  fails a run that drops iterations. Rates above 20 a second are for staging.
- **Who starts a chaos experiment (W.2).** Options: (a) Argo CD syncs the `ChaosEngine`s with a
  schedule, (b) Litmus ChaosCenter with its own schedules, (c) Argo CD installs Litmus and the
  `litmus-admin` account only, and `platform/chaos/run.sh` applies one experiment at a time.
  Chosen: (c). A sync or self-heal can never start a failure, each experiment is judged alone with
  the load running and the ledger checked after, and ChaosCenter's web server and database are
  not needed for four experiments. Litmus goes only to clusters registered with `CHAOS=allowed`,
  which `make gitops` refuses for production, and the ApplicationSet excludes production too.
- **What the probes read.** The engine publishes `facepal_payments_in_state{state}` for the
  in-flight states and `facepal_payments_oldest_unknown_seconds` (since the payment went from SENT
  to UNKNOWN), counted from the cell's database every 15 s. Every replica reports the same
  numbers, so probes aggregate them with `max`. A partial index keeps the count small.
- **The local drill is processes.** `tests/load/run-chaos.sh` kills and restarts processes under
  load (`tests/load/chaos-local.sh`) and arms iBURAQ `drop-accept` for every 10th payer so status
  inquiries run through the failures. The ledger check now reports the share of unknown statuses
  resolved within 60 s and fails a run under 99%.
- **Database drills run against PostgreSQL behind a small proxy (W.3).** Options: (a) wait for
  the staging YugabyteDB cluster; (b) a local YugabyteDB node (one node cannot show quorum or
  leader moves, and the local stack runs PostgreSQL); (c) PostgreSQL behind `tests/load/dbproxy`,
  a TCP proxy that adds a round-trip delay and can be pointed at a promoted standby. Chosen: (c)
  now and (a) in staging (`docs/runbooks/`). Go's sleep lasts at least about a millisecond on
  Linux, which doubled a 1 ms round trip in the first run; the proxy now holds each chunk with
  nanosleep and reports the round trip it really held, and the table uses that.
- **Database results (`docs/evidence/W/db-drills-local/`, 5 payments a second).** Gateway work
  waits for about 40 database round trips one after another: +1.2 ms a round trip raised its
  median from 74 to 121 ms, +2.2 ms to 168 ms (p95 206 ms, inside 300 ms). At +5.2 ms the median
  was 496 ms and the p95 676 ms: connections are held longer, the pool queues, and the target
  fails. Restore to a named point under load: every payment committed before the mark was back
  (1,621 rows, none different from the live database) in 0.6 s from a 143 MB backup. Failover
  with a synchronous standby and the primary killed with `kill -9`: switched in 0.1 s, first
  payment credited 0.2 s after the kill, 601 of 601 credited, the ledger balanced; one tap of
  602 was refused (its request was on the killed connection). Ports for the drill's extra
  servers sit below Linux's ephemeral range: one started at 55452 failed once under load.
- **Security checks (W.4) probe the running stack from outside.** Options: (a) a scanner such
  as ZAP against every service; (b) Go tests with raw HTTP and TLS against the stack the e2e
  harness starts (`tests/security/stack_test.go`, `make security`); (c) only reading code.
  Chosen: (b) for what a probe can prove (errors, methods, headers, body limits, debug
  endpoints, CORS, the connector's TLS), each named by its ASVS ID, plus reading for the rest.
  A scanner needs crawlable pages, and these are JSON APIs with signed requests; it stays for
  the staging pen test. The checklists are YAML with a Go check
  (`tests/security/checklist_test.go`) that fails when a cited test, path or finding is missing.
- **2 MiB request bodies, refused before they are read (finding W4-02).** Options: a limit at
  the edge only; per service; or one default in the shared libraries with named exemptions.
  Chosen: the shared default (`httpkit.Harden`, service-kit `HardeningFilter`,
  `facepal.http.max-body-bytes`), since services are also reached inside the cell and locally.
  The largest JSON body in any contract is far below 2 MiB. The reconciliation file upload is
  the only exemption (`facepal.http.streamed-paths`), with its own 512 MiB daily limit. A
  declared length over the limit gets 413 and the connection is closed; a body that runs past it
  is cut off.
- **nosniff below the filters.** Tomcat refuses a malformed URI before any filter runs, so the
  header is also set by an engine valve (`NosniffValve`) in service-kit, not by a per-service
  Tomcat setting.
- **The connector offers only AEAD suites (W4-03).** TLS 1.2 with ECDHE and AES-GCM or
  ChaCha20-Poly1305, on both its listener and its client; TLS 1.3 suites are fixed by Go. The
  connector's TLS peer is only FacePal's gateway (the bank's systems call its plain local port), so no legacy
  client needs the CBC-SHA suites Go allows by default.
- **Bank realm passwords (W4-06).** `length(14) and maxLength(128) and notUsername`, no history
  and no composition rules, as ASVS 2.1 asks. A bank that requires a history keeps it in its own
  identity provider, which is where its users' passwords live.
- **Results (`docs/evidence/W/security-local/`).** The first run against 13 services found no
  nosniff anywhere, 8 services waiting for a promised 64 MiB body, and CBC-SHA suites on the
  connector; all 8 checks pass after the fixes. 286 ASVS requirements: verdicts and findings in
  `docs/security/`. Findings W4-01 to W4-14: 8 fixed, 5 open, 1 accepted. W4-07 (High: no
  workload identity between services inside a cell) is open and is the next part of stage W.
- **The report is written by a script and checked in CI (W.5).** Options: (a) write
  `docs/evidence/W-report.md` by hand with charts drawn once; (b) a notebook or matplotlib that
  renders PNGs; (c) `scripts/w-report.py`, which reads every k6 summary, ledger check and drill
  output under `docs/evidence/W/`, the checklists and the findings register, and writes the report
  and SVG charts, with `--check` in `make test` (`make test-evidence`). Chosen: (c). A hand-written
  figure can drift from its evidence and nothing would notice; with (c) a new run means `make
  w-report`, and a stale report fails CI. SVG is text, so the charts diff and review like code and
  need no plotting library (PyYAML is the only dependency, as for the other scripts). Verdicts are
  computed from the data (a crossed k6 threshold, an unbalanced ledger, an open high finding), not
  typed; every staging cell says "Not run yet" until a staging run's outputs are added beside
  the local ones. Charts follow one axis per chart, the target as a dashed reference line, and
  value labels only on the passing run and on runs over the target.
