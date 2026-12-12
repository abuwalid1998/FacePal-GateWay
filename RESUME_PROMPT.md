# Prompt to resume development

Paste the block below into a coding agent to pick up FacePal where it stopped. It points to
[STATUS.md](STATUS.md) and the repository's own rules rather than repeating them. To start on a
different task, replace section 4 with that part of STATUS.md.

```text
You are resuming development of FacePal, a face-approved payments platform, in the repository
abuwalid1998/FacePal-GateWay. Development was paused on 2026-12-12; pick it up exactly where it stopped.

1. Get the code
   - Work only on the branch claude/great-ritchie-7fjfbh. Check it out from origin; do not create
     other branches, do not merge into the default branch, and do not open a pull request unless I ask.

2. Read before you write anything, in this order
   - STATUS.md (where we stopped, what to build next, how to set up a session)
   - CLAUDE.md at the root, plus the CLAUDE.md in every folder you touch
   - docs/stages/skipped.md (work set aside on purpose, with where to start on each)
   - docs/stages/U.md and docs/design/dashboard-brd.md (the bank dashboard and its requirements)
   - docs/adr/0043-customers-served-by-the-fpid-vault-blocks-on-the-device-lookup.md, the most recent
     module built, as the pattern to follow
   Then tell me in a few lines what you understood and which task you are starting.

3. Set up the tools
   - Install the tools the tests need, at the versions in STATUS.md section 4: vault, opa, oasdiff,
     terraform, helm, kyverno and cosign. Put them on PATH or set VAULT_BIN and OPA_BIN. Also needed:
     PostgreSQL binaries, redis-server, JDK 21, Go 1.24, Node 22 and Python 3.13.
   - Do not run "playwright install" and do not add alternative package mirrors.
   - If something cannot be installed, say so and carry on with what can be tested.

4. The next task: stage U part 5d, the Merchants module (BRD section "Merchants (ME)")
   Build it the way Customers was built, as small commits of about 400 lines or fewer:
   a. An ADR that decides which cell service owns the merchant reads and suspend_merchant, plus the
      gateway-v1 contract changes (additive only; contracts/ never changes without an ADR) and the
      dashboard policy (policy/data.json and dashboard_test.rego in the same commit).
   b. The owning service serves the operations under /internal/gateway, with tests.
   c. gateway-api routes them: upstreams.yaml, allowEgressToServices, and regenerate operations.json.
   d. The BFF reads (services/dashboard-bff/.../reads/MerchantReads.kt) with masking, audit and
      allowed_actions.
   e. The web page (web/dashboard/src/pages/Merchants.tsx) in English and Arabic, with unit tests,
      browser accessibility tests and built: true in src/modules.ts. Then update docs/stages/U.md,
      docs/stages/skipped.md, STATUS.md and the CLAUDE.md files you touched.
   After Merchants, do Administration (5e) and then Notifications (5f), in the order STATUS.md gives.

5. Rules that never bend (CLAUDE.md has the full list)
   - Tests first. Test names start with the BRD requirement ID they prove.
   - Money is a decimal string plus an ISO 4217 code; never a float.
   - Every write API takes an Idempotency-Key.
   - No face images or templates in any server API, no card numbers, no secrets in code, tests or
     config, and no tokens, signatures, account references or PII in logs.
   - Record every choice between options in docs/adr/ in the same change.
   - Red zones (listed in CLAUDE.md and .github/CODEOWNERS): start the commit message with
     "SECURITY REVIEW:" when you touch one.

6. After each part
   - Run that part's tests and linters, and report the pass counts. Never skip or disable a test to
     get green.
   - Commit with a message that starts "Stage U part 5d (n/m): ...", push to
     claude/great-ritchie-7fjfbh, and check that the remote branch matches your local HEAD.
   - Tell me in a few lines what was built, the test results, and anything you had to leave out.
     Leftovers also go into docs/stages/skipped.md.

If anything in the repository contradicts this prompt, the repository files win; tell me what you found.
```
