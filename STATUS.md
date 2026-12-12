# FacePal: where we stopped and where to start again

Development paused on 2026-12-12 at the product owner's request. Everything is committed and
pushed to the one branch **`claude/great-ritchie-7fjfbh`** (head at the time of writing: the
commit that adds this file, after `cce64bc`). No pull request has been opened. Nothing is
merged into the default branch.

To hand the work to a coding agent, paste the prompt in [RESUME_PROMPT.md](RESUME_PROMPT.md).

Read this file first when work resumes, then [CLAUDE.md](CLAUDE.md), then the stage card you
pick up in [docs/stages/](docs/stages/README.md).

## 1. Where we are

21 of the 26 stages are built and wait for review by their named human reviewers. Stage U is
part-built. W, X, Y and Z have not started. Milestone 1 (a sandbox payment end to end, `make e2e`)
passes; milestone 2 needs people and devices (see section 3).

| Stage | Name | State |
|---|---|---|
| A to T | Architecture, tooling, contracts, local stack, infrastructure, security, edge, service template, simulators, trust engine, FPID vault, transaction engine, merchant API, notifications, bank connector, phone SDK, POS and checkout, FaceReader, risk engine and ML, card tokens | Built, awaiting review |
| U | Bank dashboard | Parts 1 to 4 and 5a to 5c built; part 5 not finished (below) |
| V | Reconciliation | Built, awaiting review; milestone 2 still to run |
| W | Hardening | Not started |
| X | Approvals | Not started |
| Y | Production | Not started |
| Z | Pilot and scale | Not started |

Every stage card in `docs/stages/` ends with a write-up of what was built. Decisions are in
`docs/adr/` (0001 to 0043).

### The last work done (stage U part 5c, Customers, ADR-0043)

Five commits, `01e407c` to `cce64bc`:

1. Contracts and policy: gateway-v1 customer operations grew additively; the dashboard policy
   gained `change_customer_limits` and `force_re_enrolment`.
2. The FPID vault serves Customers: profile, blocks, limits within the iBURAQ caps and the bank's
   limits, re-enrolment requests (migration `V4__customers.sql`).
3. The payment path honours them: the device lookup answers SUSPENDED with a `refusal`
   (FACEPAL_BLOCKED, REENROLMENT_REQUIRED); customer limits go vault, trust engine, payment
   requests, risk engine; payments and face checks can be searched by `device_id`; the SDKs have
   words for both refusals.
4. The dashboard BFF reads `/api/customers/{ref}`, `/payments` and `/face-checks`, masked and
   audited.
5. The web page `/customers` in English and Arabic, with its unit and browser tests.

Last test results (all passing): dashboard BFF 97/97, FPID vault 67/67, trust engine 55/55,
payment requests 26/26, risk engine 65/65, transaction engine 239/239, Android SDK core 45/45,
web dashboard unit 113/113 and browser 61/61, OPA policies 22/22, contract lint, tests and
mock check, Go tests for gateway-api and contracts.

## 2. Where to start again

In this order, each step its own set of commits (keep each under about 400 lines, tests first,
an ADR for every choice):

1. **Stage U part 5d: Merchants** (BRD "Merchants (ME)" in `docs/design/dashboard-brd.md`).
   Same recipe as Customers: decide which cell service owns the merchant reads and
   `suspend_merchant` (an ADR), add the gateway-v1 operations (contracts need an ADR), serve them
   under `/internal/gateway`, route them in `services/gateway-api/upstreams.yaml`, add a
   `reads/MerchantReads.kt` in the BFF and `pages/Merchants.tsx` in `web/dashboard`, then set
   `built: true` in `web/dashboard/src/modules.ts`. `request_recall` (Fraud centre) still has no
   owner either.
2. **Stage U part 5e: Administration** (BRD "Administration and audit (AD)"): users and where each role comes from, settings (IN-04),
   maintenance windows (IN-08). `change_user_roles` already runs in the BFF (`admin/`).
3. **Stage U part 5f: Notifications** (BRD "Notification centre (NT)"), including email alerts (`services/notifications` exists
   from stage N).
4. **The rest of stage U**: the cell services that take dashboard refunds, recalls, inquiries and
   repairs (then change `tests/e2e/dashboard_test.go` to expect DONE); 25 of the 32 reports;
   the BRD acceptance run with a pilot bank.
5. **Milestone 2** (needs people, not only code): follow
   [docs/evidence/milestone-2.md](docs/evidence/milestone-2.md). It is blocked on choosing and
   signing the face models and on real devices.
6. **Stage W (Hardening)**, then X, Y and Z, from their cards.

Everything set aside on purpose, with where to start on each, is in
[docs/stages/skipped.md](docs/stages/skipped.md). It includes the gaps left in part 5c: limits
are not checked at enrolment, the vault's ceiling ignores Fraud-centre rule overrides, "last
used" comes from face checks, and the iOS words for the two refusals were not run (no Swift here).

## 3. Waiting on people, not code

- Review and sign-off of every built stage by its named reviewers (`.github/CODEOWNERS`).
  Red-zone commits are marked "SECURITY REVIEW:" in their message: contracts, crypto, the
  transaction engine's state machine, FaceReader core, ML, the connector, infrastructure,
  platform security, gateway-api, the trust and risk engines, the BFF's `policy/` and `signing/`,
  and the FPID vault's field encryption and device lookup.
- CI has never run on GitHub (stage B); run it once the branch has a pull request.
- The face models' licences (`ml/models/LICENSES.md`): the ML lead proposes, legal approves.
- A staging cell, a test POS and real phones for milestone 2.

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
| Swift | not installed here | `make sdk-ios` |
| Android SDK (`ANDROID_HOME`) | | `make sdk-android`, `make pos` |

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
- The empty `/policy` directory left on the old build machine (see skipped.md, Housekeeping)
  does not exist in a fresh container.
