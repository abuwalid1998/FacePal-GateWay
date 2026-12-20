# ADR-0064: Windows scripts for admins and testers: PowerShell with .bat launchers

- Status: accepted
- Date: 2026-12-20
- Deciders: product owner, platform lead, security lead
- Stage: tooling (follows stage B, `Makefile`, and stage D, `platform/local`)
- Related: ADR-0051 (local load harness), ADR-0052 (workload TLS), docs/golive/checklist.md

## Context

Every everyday command is a `make` target or a bash script (`scripts/*.sh`, `tests/e2e/run.sh`,
`platform/local/dev-check.sh`). The bank's and FacePal's administrators and testers mostly work on
Windows, where `make` and bash are not there by default. They asked for scripts that check a
machine, prepare each server's environment, start and stop servers and run the tests without
learning the Makefile first.

## Options

1. Language: (a) batch files only; (b) PowerShell scripts, each with a `.bat` launcher that can be
   double-clicked or run from `cmd`; (c) require WSL and call the bash scripts.
2. PowerShell version: (a) PowerShell 7 only; (b) Windows PowerShell 5.1 and PowerShell 7 (the
   launcher prefers `pwsh` and falls back to `powershell`).
3. Where each server's settings live: (a) in each server's own script; (b) in one data file,
   `scripts/windows/servers.psd1`, with a thin script per server.
4. Secrets the servers need locally (Vault token, HSM PIN): (a) ask the person to type them;
   (b) generate throwaway ones, or copy the local stack's, into the git-ignored `.local/` folder,
   and only ever pass file paths.
5. Missing tools: (a) install them; (b) check and say how to install; install with `winget` only
   when asked (`-Install`).
6. The end-to-end run (`make e2e`), which starts some twenty processes with SoftHSM and a CA:
   (a) port it to PowerShell; (b) run the bash harness through WSL.
7. Which environments the scripts may touch: (a) any; (b) local and sandbox only.

## Decision

1(b), 2(b), 3(b), 4(b), 5(b), 6(b), 7(b).

- The scripts live in `scripts/windows/`, next to the bash ones they mirror. `FacePal.psm1` holds
  the shared functions; `tools.psd1` names each tool with its minimum version and `winget` ID;
  `servers.psd1` names each server with its language, build, ports, database, the services it
  needs and its local settings. The ports are the e2e harness's (`tests/e2e/run.sh`), so a
  prepared machine and an e2e run agree.
- `prepare-<server>.ps1` (and `.bat`) for each server: checks its tools and the services it needs
  (PostgreSQL or YugabyteDB, Redis, Vault, OPA, Kafka), creates its database, writes its settings
  to `.local/servers/<server>/env.ps1` and `env.cmd`, and builds it. `-DryRun` prints every step
  and changes nothing.
- Everyday scripts: `setup` (check the machine), `test`, `lint`, `build`, `dev-up`, `dev-down`,
  `dev-check`, `start-server`, `stop-server`, `status`, `logs`, `clean` and `e2e`.
- Every script parses on Windows PowerShell 5.1 and PowerShell 7 and is plain ASCII, so 5.1 reads
  it without a byte order mark. Each `.bat` file is a launcher only, with CRLF line ends, written
  by `update-launchers.ps1` from its script's synopsis. A launcher pauses when double-clicked, so
  the window stays open, unless `FACEPAL_NO_PAUSE` is set (scheduled tasks, `cmd /c`).
  `.gitattributes` checks every text file out with LF, on Windows too, and only `*.bat` and
  `*.cmd` with CRLF, so `core.autocrlf` breaks neither cmd, nor the bash scripts run in WSL, nor
  the tests that read YAML and Dockerfiles line by line (the first Windows CI run failed
  `contracts/callers_test.go` on CRLF checkouts).
- A launcher runs its script with `-File`, which passes `-Suite go,contracts` as one string, not
  a list; list parameters are split and checked by `Split-FacePalList` instead of `ValidateSet`.
- `test` and `lint` print one table: PASS, FAIL, SKIP (the tool is not installed: never counted
  as passed) or PLAN (`-DryRun`). The exit code is 1 when anything failed.
- `tests/scripts` (`make test-scripts`) checks them on every machine that has `pwsh`: that each
  file parses and uses no PowerShell 7 only syntax, PSScriptAnalyzer finds no warning, each
  server has both scripts and its catalogue entry is complete, every placeholder resolves, the
  ports match the e2e run, `-DryRun` plans the right steps and changes nothing, secrets are made
  once, kept private and never printed, and production is refused. The launchers are checked as
  text; nothing here runs `cmd`.
- Secrets: a generated value is written once to `.local/secrets/` and never printed or logged.
  `-FetchDevSecrets` copies the local stack's Vault token and HSM PIN from its `dev-secrets`
  volume into the same folder.
- `-Environment production` is refused. Production is changed by a person following
  docs/golive/checklist.md, never by a script (`scripts/env.sh`, `person_only`).
- Kotlin tests find PostgreSQL on Windows: `LocalPostgres` looks for `pg_ctl.exe` and
  `initdb.exe`, also under `C:\Program Files\PostgreSQL\<version>\bin`, and starts without a
  Unix socket directory there. Its commands write to a file rather than a pipe, because on
  Windows the server `pg_ctl start` leaves running inherits the pipe and the read never ends.

## Consequences

- Admins on Windows get one command per job, with the same names as the `make` targets.
- `servers.psd1` is a second place where ports and settings are written. Its test compares the
  ports with `tests/e2e/run.sh`, so a port changed in one and not the other fails.
- The connector's installer writes a Linux layout (systemd, `/etc`); on Windows its prepare script
  builds the binary and checks the tools, and the install is done on the bank's Linux server.
- `make e2e`, the load runs and the chaos drill need WSL on Windows. `e2e.ps1` says so when WSL
  is missing.
- `.github/workflows/windows-scripts.yml` runs `tests/scripts` on Linux with PowerShell 7 and on
  a Windows runner with PowerShell 7 and Windows PowerShell 5.1; there it also runs the `.bat`
  launchers through `cmd`, `setup.bat`, `test.bat -Suite contracts`, and the Kotlin database
  tests with the runner's PostgreSQL. It runs on pull requests that touch the scripts.
