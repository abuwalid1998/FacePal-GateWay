# FacePal on Windows: admin and test scripts

One command per job, for administrators and testers on Windows. Each script has a `.bat` launcher
of the same name: double-click it, or run it from `cmd` or PowerShell with the options below.
Every script takes `-DryRun`, which shows each step and changes nothing. Why they look like this:
[ADR-0064](../../docs/adr/0064-windows-admin-and-test-scripts.md).

They run on Windows PowerShell 5.1 (built into Windows) and PowerShell 7 (`pwsh`, used when it is
installed). Local and sandbox machines only: `-Environment production` is refused, because
production is changed by a person following [the go-live checklist](../../docs/golive/checklist.md).

## First time on a machine

```bat
scripts\windows\setup.bat
```

```bat
scripts\windows\setup.bat -Group all -Install
```

```bat
scripts\windows\dev-up.bat
```

```bat
scripts\windows\prepare\prepare-all.bat -FetchDevSecrets
```

```bat
scripts\windows\start-server.bat -All -WaitSeconds 90
```

1. `setup` checks the tools against their minimum versions and says how to get each missing one;
   with `-Install` it installs them with `winget`.
2. `dev-up` starts the local stack in Docker (YugabyteDB, Redis, Kafka, Vault, SoftHSM, the bank
   and iBURAQ simulators, the risk model, Grafana) and loads the seed data.
3. `prepare-all` prepares every server (below); `-FetchDevSecrets` copies the stack's Vault token
   and HSM PIN so the servers can use its Vault.
4. `start-server -All` starts the simulators, the risk model, the Go services and the Kotlin
   services, each waiting until the one before says it is ready. The simulators and the model
   the stack already runs keep their ports; those servers are left to the stack.

## Every script

| Launcher | What it does | Useful options |
|---|---|---|
| `setup.bat` | Checks (and installs) the tools | `-Group core,web,stack,data,hsm,e2e` or `all`; `-Install` |
| `test.bat` | Runs the tests, one summary table | `-Suite kotlin,go,contracts,policies,python,node,scripts,web,reports,risk-ml` or `all`; `-Project transaction-engine`; `-Race`; `-Browser` |
| `lint.bat` | Formatters and static checks | `-Suite kotlin,go,contracts,policies,powershell,launchers`; `-Fix` |
| `build.bat` | Builds servers | `-Name transaction-engine,bank-sim` (default: all) |
| `dev-up.bat` | Starts the local stack (`make dev`) | `-NoBuild`; `-NoSeed` |
| `dev-check.bat` | Every stack service green or red (`make dev-check`) | |
| `dev-down.bat` | Stops the stack and drops its data (`make dev-down`) | `-KeepVolumes` |
| `prepare\prepare-<server>.bat` | Prepares one server | `-Install`; `-SkipBuild`; `-FetchDevSecrets`; `-Strict`; `-DbHost`, `-DbPort`, `-DbUser` |
| `prepare\prepare-all.bat` | Prepares every server, or `-Name a,b` | the same as above |
| `start-server.bat` | Starts prepared servers in the background | `-Name a,b` or `-All`; `-WaitSeconds 90` |
| `stop-server.bat` | Stops them | `-Name a,b` or `-All` |
| `status.bat` | Prepared, running, ready: one row per server | `-Name a,b` |
| `logs.bat` | The end of a server's log | `-Name x`; `-Tail 200`; `-Follow`; `-Errors` |
| `clean.bat` | Removes what these scripts made in `.local` | `-Secrets`; `-Gradle` |
| `e2e.bat` | The end-to-end payment, or another bash-only check, in WSL | `-Target e2e,load,load-risk,chaos-drill,db-drills,security,test-policies,facereader,reports`; `-Set RATE=1000` |
| `update-launchers.bat` | Rewrites the `.bat` launchers from the scripts | `-Check` |

A test or lint check whose tool is missing is reported **SKIP**, never PASS: a skipped check
proves nothing. The exit code is 1 when anything failed, so the scripts work in scheduled tasks
(set `FACEPAL_NO_PAUSE=1` so a launcher does not wait for a key press).

## What "prepare" does for a server

`prepare-<server>` reads the server's entry in [servers.psd1](servers.psd1) and:

1. checks the tools it needs ([tools.psd1](tools.psd1));
2. checks that the services it needs answer: PostgreSQL or YugabyteDB, Redis, Vault, OPA, Kafka
   (a warning, or a failure with `-Strict`);
3. creates its database;
4. makes its throwaway secrets in `.local\secrets` (24 random bytes each, readable by you only,
   never printed) or copies the local stack's with `-FetchDevSecrets`;
5. writes its settings to `.local\servers\<server>\env.ps1` and `env.cmd` (secrets appear there as
   file paths, never values);
6. builds it: Kotlin with `gradlew bootJar`, Go into `.local\bin`, the risk model into a Python
   environment in `.local\venv` with a small trained model, the dashboard with `npm`.

| Server | Kind | Port | Ready check |
|---|---|---|---|
| fpid-vault, trust-engine, payment-request, transaction-engine, merchant-api, risk-engine, dashboard-bff, reconciliation | Kotlin | 8095 to 8107 | `/actuator/health/readiness` on port + 1000 |
| notifications, token-service, gateway-api, cell-router | Go | 8094, 8103, 8106, 8447 | `/readyz` on port + 1000 |
| bank-sim, iburaq-sim, signin-sim | Go simulators | 8091, 8092, 8105 | `/healthz` or `/readyz` on port + 1000 |
| risk-model | Python | 8101 | `/v2/health/ready` |
| dashboard-web | static build | served by dashboard-bff | |
| connector | Go, bank side | 18443 | built and checked only: it is installed on the bank's Linux server |

The ports are the end-to-end run's (`tests/e2e/run.sh`); a test fails when the two differ.
Kotlin services run plain HTTP here (no `WORKLOAD_TLS_DIR`); the end-to-end run in WSL uses
mutual TLS as production does.

## Everything stays in `.local`

`.local\` at the repository root is git-ignored and holds everything these scripts make: settings
(`servers\`), throwaway secrets (`secrets\`), Go programs (`bin\`), Python environments
(`venv\`), process ids (`run\`) and logs (`logs\`). `clean.bat` removes it all but the secrets;
`clean.bat -Secrets` removes those too.

## Adding a server or a script

- A server: add its entry to `servers.psd1`, copy a `prepare\prepare-<server>.ps1` and change the
  name, then run `update-launchers.bat`.
- A script: start it with comment help whose `.SYNOPSIS` says what it does in one line, import
  `FacePal.psm1`, then run `update-launchers.bat`. Keep it plain ASCII and Windows PowerShell 5.1
  syntax (no `??`, `?.`, `&&` or `||`).
- Check: `make test-scripts` (or `test.bat -Suite scripts`) and `lint.bat -Suite powershell,launchers`.
  CI runs the same tests on Windows with both PowerShells (`.github/workflows/windows-scripts.yml`).
