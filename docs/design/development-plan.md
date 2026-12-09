# FacePal development plan: stages A to Z

_Author: Amjad Khaliliah, Founder of FacePal and Solution Architect · ​Dec 9, 2026_

> Converted from the original PDF for agents and reviewers. Figures are not reproduced; their captions are kept. Tables are kept as fixed-width blocks.

## In short

FacePal is built in 26 stages, A to Z, with four milestones: a sandbox payment works, a phone pays in sandbox, the PMA approves and tests pass, and the pilot reaches 100%. Stages run in the order of their dependencies; several can run side by side.

Each stage is written as a card a coding agent can pick up: a goal, what to build, a prompt to paste, the tests that prove it is done, and who must review it. A stage is split into small tasks, and each task is one branch and one pull request.

```text
Milestone                  Reached after        Proof
                           stage
1. Sandbox payment         L                    A simulated phone approval moves money
works                                           through the iBURAQ simulator, end to end,
                                                in the sandbox
2. Phone pays in           V                    A real Android and iOS phone pay at a test
sandbox                                         POS with a live face check; the dashboard
                                                shows it
3. Approved and tested     X                    PMA approval, penetration test, liveness lab,
                                                load and failover tests passed
4. Pilot at 100%           Z                    All pilot customers of the first bank enabled;
                                                service level objectives met throughout an
                                                agreed observation period
```

## How to build with a coding agent

The agent writes most of the code; people decide what to build, review every pull request, and own anything that touches money, keys or faces. Specs and tests come before code, so the agent always has a clear target.

### Ten working rules

1. One task, one branch, one pull request. Tasks stay small: under about 400 changed lines each.

2. Spec first. Each task starts from its stage card and the contracts in contracts/ ; the agent may not invent an API.

3. Tests first. The agent writes failing tests from the "Done when" list, then the code that makes them pass.

4. Plan before code. For anything bigger than a small fix, ask the agent for a plan, read it, then let it build.

5. Keep context in the repository. CLAUDE.md files, decision records and stage cards hold the knowledge, not chat history.

6. No real secrets or data. The agent works with SoftHSM, Vault dev mode, simulators and synthetic customers only.

7. CI is the judge. A pull request merges only when lint, tests, contract checks, security scans and coverage pass.

8. Humans own the red zones: cryptography, the FaceReader models, the transaction state machine, money amounts and anything that reaches a bank or iBURAQ.

9. Write down every decision. When the agent and reviewer choose between options, the choice goes into docs/adr/ in the same pull request.

10. Finish the stage card. A stage is done only when every "Done when" item is ticked and its demo is recorded.

### Repository layout (one monorepo)

```text
facepal/
  CLAUDE.md                    rules every agent session reads first
  docs/
    adr/                       architecture decision records
    stages/                    one file per stage card, A.md to Z.md
    design/                    solution design, tech stack, BRD, journey
  contracts/
    openapi/                   payment API v1, gateway API v1, merchant API
    events/                    Avro schemas for every event
    iso20022/                  message mappings and samples
  infra/                       Terraform modules and environments
  platform/                    Argo CD apps, Helm charts, policies, dashboards
  services/                    one folder per backend service (Kotlin, Go)
  connector/                   bank connector (Go) and installer
  sdk/android  sdk/ios         FacePal SDK
  sdk/facereader-core          C++ FaceReader core and model loader
  pos/                         Android POS plug-in
  web/checkout                 checkout.js
  web/dashboard                bank dashboard (React) and its back end
  ml/                          training pipelines, features, model cards
  sim/                         iBURAQ, bank, iDplus and card scheme simulators
  tests/e2e  tests/load        end-to-end and k6 load tests
  tenants/                     bank tenant files
```

### CLAUDE.md template (root of the repository)

The live version of this template is the repository's root `CLAUDE.md`.

```markdown
# FacePal: rules for coding agents

## What FacePal is
Face-approved payments. The bank keeps the money; FacePal proves who approved.
Face data never leaves the phone. Read docs/design/ before changing behaviour.

## Stack
Kotlin on JDK 21 + Spring Boot for payment services; Go for edge and connector;
Python for ML; YugabyteDB, Redis, Kafka; Kubernetes; Terraform; Argo CD.

## Commands
make dev     start the local stack (simulators included)
make test    unit and contract tests
make e2e     end-to-end sandbox payment
make lint    formatters and static analysis

## Always
- Start from the stage card in docs/stages/ and the contracts in contracts/.
- Write tests first; keep each pull request under ~400 lines.
- Money is a decimal string plus ISO 4217 currency. Never floats.
- Every write API takes an Idempotency-Key.
- Log with trace IDs; never log tokens, signatures, account references or PII.

## Never
- Never add fields for face images or templates to any server API.
- Never store card numbers; use token references.
- Never put secrets in code, tests or config; use Vault references.
- Never change contracts/ without a matching ADR.
- Never edit files under services/transaction-engine/state/ or any crypto code
  without flagging the pull request for security review.
```

Each service folder also gets a short CLAUDE.md with its purpose, its contracts, its commands and its red zones.

### Stage card template (docs/stages/X.md)

```text
# Stage X: <name>
Goal: <one sentence>
Depends on: <stages>
Build: <deliverables>
Tasks: <list of small tasks>
Agent prompt: <the prompt below>
Done when: <checklist of tests and demos>
Human review: <roles that must approve>
```

### The loop for every task

1. Open the stage card and pick the next task.

2. Ask the agent: "Read CLAUDE.md and docs/stages/X.md. Plan task X.n; list files you will change and tests you will write. Do not write code yet."

3. Review the plan; correct it.

4. Ask the agent to write the failing tests, then the code, then run `make lint test`.

5. Open the pull request; CI runs; a person reviews and merges.

6. Tick the task in the stage card and the tracker below.

## Roadmap and tracker

stages A to Z in five phases, with four milestones

Foundations and the FaceReader start early because everything else depends on them; production waits for the approvals in stage X.

Set each stage's status here as work moves; the stage cards below hold the detail.

```text
Stage   Name                    Depends on   Status
A       Architecture and repo   None         ​ Not started
B       Tooling and CI          A            ​ Not started
C       Contracts               A, B         ​ Not started
D       Local dev stack         B            ​ Not started
E       Environment as code     B            ​ Not started
F       Security foundations    E            ​ Not started
G       Edge and gateway        C, F         ​ Not started
H       Service template        D, E         ​ Not started
I       Simulators              C, H         ​ Not started
J       Trust engine            G, H         ​ Not started
K       FPID vault              F, H         ​ Not started
L       Transaction engine      I, J, K      ​ Not started
M       Merchant API            L            ​ Not started
N       Notifications           H, L         ​ Not started
O       Bank connector          J, L         ​ Not started
P       Phone SDK               J, K         ​ Not started
Q       POS and checkout        M, P         ​ Not started
R       FaceReader              B            ​ Not started
S       Risk engine and ML      H, L         ​ Not started
T       Card tokens             K, L         ​ Not started
U       Bank dashboard          L, N, S      ​ Not started
V       Reconciliation          I, L, U      ​ Not started
W       Hardening               V            ​ Not started
 Stage    Name                     Depends on     Status
 X        Approvals                R, W           ​ Not started
 Y        Production               E, F, W        ​ Not started
 Z        Pilot and scale          X, Y           ​ Not started
```

## Stages A to F: foundations

These six stages give every later stage a repository, a local stack, contracts to build against and a sandbox to deploy to. Nothing here moves money yet.

### A. Architecture and repository

```text
Item             Detail
Goal             One monorepo with rules, decisions and stage
                 cards that every agent session reads
Build            Repository layout above; root and per-folder
                  CLAUDE.md ; docs/design/ with the FacePal
                 documents (solution design, tech stack, dashboard
                 BRD, customer journey) as Markdown; ADR
                 template and the first ADRs (monorepo, Kotlin and
                 Go, YugabyteDB, cells); all 26 stage cards in
                  docs/stages/
Done when        A new agent session can answer "what does
                 FacePal do, and where does the transaction engine
                 live?" from the repository alone
Human review     Solution architect
Depends on       Nothing
```

> **Agent prompt.** Read docs/design/. Create the monorepo layout in docs/stages/A.md, a root CLAUDE.md from the template, an ADR template in docs/adr/0000-template.md, and ADRs 0001 to 0004 for the decisions listed in the card. Then create docs/stages/B.md to Z.md from the stage list in A.md. Do not write application code.

### B. Build tooling and CI skeleton

```text
Item           Detail
Goal           Every engineer and agent runs the same tools with
               one command
Build          Dev container with pinned tool versions; root
                Makefile ( dev , test , lint , e2e ); GitHub
               Actions for lint, test, build, SBOM, cosign signing
               and Trivy scans; pre-commit hooks; Renovate;
               CODEOWNERS that require security review for
               red-zone paths
Done when      A sample Kotlin and a sample Go service build, test,
               scan and sign in CI
Human review   Platform lead
Depends on     A
```

> **Agent prompt.** Read CLAUDE.md and docs/stages/B.md. Add a dev container, a root Makefile and GitHub Actions workflows for lint, test, build, SBOM (Syft), scan (Trivy) and sign (cosign keyless). Add CODEOWNERS so that contracts/, services/*/crypto/, services/transaction-engine/state/ and sdk/facereader-core/ need the security team. Prove it with two hello-world services, one Kotlin and one Go.

### C. Contracts

```text
Item           Detail
Goal           Every interface written down before anyone builds
               it
Build          OpenAPI 3.1 for the payment API v1 (payment
               requests, approvals, results, refunds, enrolments,
               device revocations), the merchant API and the
               gateway API v1 from the BRD; Avro schemas for the
               ten events; JSON schema of the signed approval
               challenge; ISO 20022 mapping notes for pacs.008,
               pacs.002, pacs.028, camt.056 and camt.029;
               generated clients and mock servers
Item           Detail
Done when      Contract linting passes; mock servers answer
               every endpoint; a breaking change fails CI
Human review   Solution architect, security lead for the challenge
               format
Depends on     A, B
```

> **Agent prompt.** Read docs/design/ sections 4.10 and the BRD gateway contract. Write contracts/openapi/payment-v1.yaml, merchant-v1.yaml and gateway-v1.yaml, contracts/events/*.avsc for the events listed, and contracts/challenge.schema.json. Money is a decimal string with an ISO 4217 code. Every POST takes an Idempotency-Key. Errors use RFC 9457. Add Spectral linting, oasdiff breaking- change checks and Prism mocks.

### D. Local development stack

```text
Item           Detail
Goal           The whole system runs on one laptop with
               simulators
Build          Docker Compose (or kind) with YugabyteDB,
               Redis, Kafka, schema registry, Vault in dev mode,
               SoftHSM, an OpenTelemetry collector and Grafana;
               seed data with synthetic banks, merchants and
               customers
Done when      make dev brings everything up and make dev-
               check reports all green
Human review   Platform lead
Depends on     B
```

> **Agent prompt.** Read CLAUDE.md and docs/stages/D.md. Create a docker-compose stack under platform/local with the services listed, health checks, and a seed job that loads synthetic data from sim/seed/. Add make dev and make dev-check. No real data and no real keys; SoftHSM only.

### E. Environment as code

```text
Item           Detail
Goal           The sandbox environment at Site B is built entirely
               from code
Build          Terraform modules for network, Kubernetes,
               registry, object storage and HSM link; Terragrunt
               settings for sandbox; Argo CD bootstrap with
               ApplicationSets; Helm base chart for services; the
               six make targets from the tech stack document
Done when      Deleting and rebuilding sandbox from an empty
               account succeeds with no manual steps
Human review   Platform lead, plus a second platform engineer on
               every Terraform plan
Depends on     B
```

> **Agent prompt.** Read docs/design/techstack.md. Write Terraform modules under infra/modules/ (network, k8s, registry, storage, hsm-link) and infra/live/sandbox/site-b/. Bootstrap Argo CD from platform/bootstrap/. Add make site, gitops, vault, cell, smoke. Plans must show no public endpoints except the edge.

### F. Security foundations

```text
Item           Detail
Goal           Secrets, identities and signed software in place
               before any payment code
Build          Vault with auto-unseal; cert-manager with an
               internal certificate authority; SPIRE workload
               identities; Kyverno policies (signed images only, no
               privileged pods, limits required); Falco; default-
               deny network policies; Keycloak for staff with
               hardware keys
Done when      An unsigned image is refused; a pod gets a
               database password from Vault that expires; a
               policy test suite runs in CI
Item            Detail
Human review    Security lead
Depends on      E
```

> **Agent prompt.** Read docs/design/techstack.md, Security stack. Add Argo CD applications for Vault, cert-manager, SPIRE, Kyverno and Falco under platform/security/. Write Kyverno policies and their tests with the kyverno CLI. Show a demo where an unsigned image is rejected. Do not generate or store any real keys.

## Stages G to L: the core payment path

These six stages carry a payment from a signed approval to a credit in the iBURAQ simulator. At the end of stage L, milestone 1 is reached: a sandbox payment works end to end.

### G. Edge and API gateway

```text
Item            Detail
Goal            One front door that authenticates every caller and
                routes to the right cell
Build           Envoy Gateway configuration; mutual TLS for
                banks and terminals; OAuth 2.0 client credentials
                for merchants and the dashboard; app attestation
                token check (stubbed until stage P); per-tenant
                rate limits; cell router reading tenant files; trace
                headers
Done when       Calls without valid credentials are refused; a
                tenant's calls land in its cell; rate limits return 429
                with Retry-After
Human review    Security lead
Depends on      C, F
```

> **Agent prompt.** Read contracts/openapi/ and docs/stages/G.md. Configure Envoy Gateway under platform/edge/ with routes for every path in payment-v1 and gateway-v1, mTLS listeners, an OAuth 2.0 filter, rate limits per tenant and a cell router that reads tenants/*.yaml. Write tests that prove each refusal case.

### H. Service template and observability

```text
Item           Detail
Goal           Every new service starts complete: logs, traces,
               metrics, health, security, outbox
Build          Kotlin Spring Boot template and Go template with
               OpenTelemetry, structured logs that mask
               sensitive fields, health and readiness checks, Vault
               database credentials, transactional outbox with
               Debezium, Flyway migrations, Helm values file;
               Prometheus, Loki, Tempo and Grafana installed; a
               standard service dashboard
Done when      make new-service NAME=x creates a service that
               deploys to sandbox and shows up on its dashboard
               with traces
Human review   Platform lead
Depends on     D, E
```

> **Agent prompt.** Read CLAUDE.md. Create templates/kotlin-service and templates/go-service with the features in docs/stages/H.md and a make new-service target. Logs must mask fields named in platform/logging/mask.yaml. Install the observability stack through Argo CD and add a Grafana dashboard template.

### I. Simulators: iBURAQ, bank and iDplus

```text
Item           Detail
Goal           Realistic partners to test against long before a real
               bank is connected
Item           Detail
Build          iBURAQ simulator that accepts pacs.008 and
               answers pacs.002 (accepted or rejected), answers
               pacs.028 inquiries, can delay or drop answers, and
               writes a 00:00 reconciliation file; a bank
               orchestrator simulator with balances and limits; an
               iDplus simulator; scenario switches for every
               failure in the customer journey document
Done when      Each failure scenario (no funds, over limit, timeout,
               reject, duplicate) can be triggered by a test
Human review   Solution architect; later checked against the pilot
               bank's iBURAQ test environment
Depends on     C, H
```

> **Agent prompt.** Read contracts/iso20022/ and docs/design/customer-journey.md, section "When something goes wrong". Build sim/iburaq, sim/bank and sim/idplus as Go services from the template. Every failure in that section must be triggerable through a scenario header. Produce the reconciliation file at a configurable time.

### J. Trust engine and payment request service

```text
Item           Detail
Goal           Signed requests out, verified approvals in
Build          Payment request service: create request, ES256-
               signed link, nonce, 120-second expiry, QR and NFC
               payloads. Trust engine: verify ECDSA P-256
               signatures against the device public key, nonce
               unused, not expired, every field matching,
               attestation result, liveness evidence within tenant
               thresholds; replay store in Redis; signing through
               PKCS#11 (SoftHSM locally)
Done when      Tests prove that a changed amount, merchant,
               terminal or timestamp, a reused nonce or an
               expired request are all refused; fuzz tests on the
               parser pass
Item           Detail
Human review   Security lead and a cryptography reviewer (red
               zone)
Depends on     G, H
```

> **Agent prompt.** Read contracts/challenge.schema.json and docs/design/ sections 4.8 and 4.6. Build services/payment-request and services/trust-engine. Use Nimbus JOSE and the PKCS#11 provider; never handle raw private keys. Write the refusal tests first, one per field in the challenge, then the code. Add property-based and fuzz tests.

### K. FPID vault, tenants and device registry

```text
Item           Detail
Goal           Customer records that hold references, never
               secrets
Build          FPID records with field encryption through Vault
               Transit; device registry with public keys and
               attestation results; consent records; tenant
               service reading tenants/ ; enrolment and
               revocation APIs; deletion on switch-off
Done when      A database dump shows no readable account
               references; revoking a device makes its next
               approval fail within 1 second
Human review   Security lead, data protection officer
Depends on     F, H
```

> **Agent prompt.** Read docs/design/ section 4.9 and docs/stages/K.md. Build services/fpid-vault with the enrolment and device revocation endpoints from payment-v1. Encrypt reference fields with Vault Transit. Add a test that scans a database export for plaintext references and fails if any are found.

### L. Transaction engine

```text
Item            Detail
Goal            Every payment runs once, through the state
                machine, to a defined end
Build           State machine from the solution design (Created
                to Final, with Held, Unknown, Declined, Rejected,
                Expired, Cancelled, Refunded); idempotency keys;
                timeouts per state; pacs.028 inquiries at 10, 30 and
                60 seconds; compensation that releases holds;
                outbox events; routing to the bank simulator
                through a temporary connector stub
Done when       Milestone 1: a scripted phone approval runs
                through J, K and L to a credit in the iBURAQ
                simulator; every state transition has a test; a chaos
                test that kills pods mid-payment never charges
                twice
Human review    Solution architect and security lead (red zone)
Depends on      I, J, K
```

> **Agent prompt.** Read docs/design/ section 4.5 and contracts/events/. Build services/transaction-engine. Model the states and transitions as an explicit table in state/transitions.kt and generate tests from it so that every allowed and every forbidden transition is covered. Use the outbox for every event. Then write tests/e2e/sandbox_payment.spec that proves milestone 1.

## Stages M to R: merchants, banks, phones and the FaceReader

These stages connect the payment path to the real world: merchants, banks, phones and terminals. Stage R, the FaceReader, starts early as its own track because models need the longest lead time.

### M. Merchant API and checkout service

```text
Item           Detail
Goal           Merchants and terminals can create, track and
               refund payments
Build          Merchant API from merchant-v1.yaml : create
               request, result long-poll, cancel, refund; HMAC-
               SHA256 signed webhooks with timestamp and 5-
               minute window; merchant and terminal registry;
               merchant sandbox keys
Done when      A test merchant creates a request, receives a
               signed payment.final webhook and refunds it;
               webhooks older than 5 minutes are rejected by the
               sample receiver
Human review   Backend lead
Depends on     L
```

> **Agent prompt.** Read contracts/openapi/merchant-v1.yaml and docs/stages/M.md. Build services/merchant-api from the Kotlin template. Webhook signatures use HMAC-SHA256 over timestamp + body with secrets from Vault. Ship a sample receiver in examples/webhook-receiver that verifies signatures and rejects old ones.

### N. Notification service

```text
Item           Detail
Goal           Every message that leaves FacePal goes through
               one service
Build          Go service for push through FCM and APNs (wake-
               up with request ID only), webhooks to merchants
               and bank connectors, server-sent events for the
               dashboard; retries with back-off; delivery records
Done when      A push reaches a test phone within 2 seconds in
               sandbox; a failed webhook retries and lands in the
               dead-letter topic after the last attempt
Human review   Backend lead
Item           Detail
Depends on     H, L
```

> **Agent prompt.** Read docs/stages/N.md and contracts/events/. Build services/notifications in Go. Push payloads carry only the request ID and a display string, never amounts or account data. Add retry with exponential back-off, a dead-letter topic and an SSE endpoint for the dashboard.

### O. Bank connector and enrolment

```text
Item           Detail
Goal           The real package a bank installs, replacing the stub
               from stage L
Build          Go connector: receives verified instructions (JWT,
               ES256) over mutual TLS, checks the signature with
               JWKS and its local replay cache, calls the bank
               orchestrator through an adapter interface, returns
               results; forwards enrolment registrations and
               revocations; PKCS#11 to the bank's HSM; signed
               installer with sandbox and live modes
Done when      facepal-connector install --mode sandbox
               works on a clean Linux server; a replayed
               instruction is refused; the adapter passes the
               contract tests against the bank simulator
Human review   Security lead; a pilot bank's architects review the
               package
Depends on     J, L
```

> **Agent prompt.** Read docs/design/ section 4.10, the Plug and Play scripts in the FacePal design, and docs/stages/O.md. Build connector/ in Go with an Adapter interface for the bank orchestrator and a simulator adapter. Verify JWTs with JWKS from the gateway, reject replays by jti, and sign releases with cosign.

### P. Phone SDK for Android and iOS

```text
Item           Detail
Goal           A bank app can add FacePal with two calls
Build          Android (Kotlin) and iOS (Swift) SDKs: init and
                approve ; setup flow with consent and limits; deep
               links (App Links, Universal Links); link signature
               check; hardware key creation with attestation;
               challenge signing; certificate pinning; Play
               Integrity and App Attest; remote settings; fallback
               to the bank's confirmation; Arabic and English; a
               sample bank app. Uses a mock FaceReader until
               stage R lands
Done when      The sample app enrols and pays in sandbox on a
               real Android and a real iPhone; keys are proven
               hardware-backed by attestation; UI tests run in CI
               on a device farm
Human review   Mobile lead, security lead for keys and pinning
Depends on     J, K
```

> **Agent prompt.** Read docs/design/ components 01 to 04, docs/design/customer-journey.md Part A and docs/stages/P.md. Build sdk/android and sdk/ios with the public API FacePal.init and FacePal.approve. Keys must be non-exportable and hardware-backed; fail closed if attestation fails. Use the FaceReader interface in sdk/facereader-core/api with the mock implementation for now. Include a sample bank app for each platform.

### Q. POS plug-in and web checkout

```text
Item           Detail
Goal           Shops and websites can start FacePal payments
Item           Detail
Build          Android POS plug-in: FacePal key, request creation,
               NFC NDEF presentation, dynamic QR in the PMA
               format with the "Quick" brand, request to phone
               number, result screen, slip, refund. checkout.js :
               button, app hand-off on phones, QR on computers,
               subresource integrity; target size under 30 KB
Done when      A test terminal and a test website each complete a
               sandbox payment with the sample bank app; the
               QR passes the PMA format check once the
               specification is obtained
Human review   Mobile lead; the acquirer's terminal team
Depends on     M, P
```

> **Agent prompt.** Read docs/design/customer-journey.md Part B and docs/stages/Q.md. Build pos/ as an Android app using the terminal vendor SDK behind an interface (with an emulator implementation), and web/checkout in TypeScript with no framework. Keep the QR encoder behind an interface until the PMA specification is confirmed.

### R. FaceReader (own track)

```text
Item           Detail
Goal           A face, pulse and deepfake check that runs on the
               phone in about 1.5 seconds
Build          C++ core with Kotlin and Swift bindings; face
               detection and landmarks; embedding and matcher;
               rPPG pulse model; deepfake, replay and injection
               detectors; template encryption with a hardware
               key; evaluation harness with labelled test sets split
               by age, skin tone and head covering; attack test kit
               (photos, screens, masks, deepfake videos); signed
               model packages
Item             Detail
Done when        First-look success at least 97% and false match no
                 higher than 1 in 100,000 on the test set; attack kit
                 fully caught; median check under 1.5 seconds on
                 the reference mid-range phone; model cards
                 written
Human review     ML lead, security lead, an external liveness lab
                 before stage X
Depends on       B; plugs into P
```

> **Agent prompt.** Read docs/design/ section 4.6 and docs/stages/R.md. Build sdk/facereader-core in C++17 implementing the interface in sdk/facereader-core/api. Start with licensed pretrained models listed in ml/models/LICENSES.md; never train on customer data. Write the evaluation harness in ml/eval first, then improve models until the targets in the card pass. Report every metric per group.

The FaceReader is the highest-risk stage. The agent can build the pipeline, harness and bindings quickly, but model quality, attack resistance and fairness need ML experts and an independent lab.

## Stages S to V: intelligence and operations

These stages add the risk score, card tokens, the bank's console and the daily money matching. At the end of stage V, milestone 2 is reached: a real phone pays at a test POS with a live face check, and the dashboard shows it.

### S. Fraud and risk engine with the ML platform

```text
Item             Detail
Goal             A score from 0 to 100, with reasons, in under 100
                 ms for every payment
Item           Detail
Build          Feature definitions in Feast (online on Redis,
               offline on Iceberg); rules engine for limits, velocity
               and bank policy; LightGBM baseline trained on
               synthetic and public fraud data, served by KServe;
               bands Low, Medium, High, Critical with tenant
               overrides; top five reasons; hold queue for High;
               face fraud codes FF-01 to FF-09; Kubeflow
               pipelines and MLflow registry; shadow and canary
               rollout
Done when      p95 under 100 ms at 1,000 payments per second
               per cell in a load test; every band triggers its action
               in end-to-end tests; a new model goes from
               registry to shadow to live with one approval
Human review   ML lead, fraud lead (model risk owner)
Depends on     L, H
```

> **Agent prompt.** Read docs/design/ section 4.7 and docs/stages/S.md. Build services/risk- engine (Kotlin) calling a KServe LightGBM model, with rules evaluated before the model. Write features in ml/features with Feast. Every decision returns score, band, model version and five reasons. Add a k6 test for the latency target.

### T. Card token service (can follow the pilot)

```text
Item           Detail
Goal           Customers can pay from a linked Visa or
               Mastercard without FacePal seeing card numbers
Build          Token service in an isolated network segment; Visa
               Token Service and Mastercard MDES sandbox
               clients; token lifecycle; card path through the
               acquirer; PCI DSS controls and evidence
Done when      A sandbox card is tokenised, used for a payment
               and deleted; a scan proves no card numbers exist
               outside the segment
Human review   Security lead, PCI assessor
Item               Detail
Depends on         K, L
```

> **Agent prompt.** Read docs/design/ component 13 and docs/stages/T.md. Build services/token- service in its own namespace with strict network policies. Use scheme sandbox APIs only. Add a data loss prevention test that fails if any 13 to 19 digit card-like number appears in logs or databases outside the segment.

Account-to-account payments through iBURAQ are the pilot default, so stage T can move after the pilot if time is short.

### U. Bank dashboard

```text
Item               Detail
Goal               The console from the Bank Dashboard BRD, ready
                   for bank staff
Build              React front end and Kotlin backend-for-frontend;
                   Keycloak sign-in; eleven roles with OPA policies;
                   maker-checker; overview, live monitor with the
                   transaction journey animation, transactions, face
                   checks (scores only), fraud centre, exceptions EX-
                   01 to EX-10 with allowed fixes, 32 reports,
                   integration status for PMA services, SDK and
                   gateway; SSE live updates
Done when          The BRD's acceptance tests pass; an action that
                   moves money cannot complete without a second
                   approver; accessibility checks pass
Human review       Product owner, a pilot bank's operations and fraud
                   teams
Depends on         L, N, S
```

> **Agent prompt.** Read docs/design/dashboard-brd.md and contracts/openapi/gateway-v1.yaml. Build web/dashboard (React, TypeScript) and services/dashboard-bff (Kotlin). Enforce roles and maker- checker in the BFF with OPA, never in the browser. Build one module at a time in the BRD's order and turn each BRD requirement ID into a test name.

### V. Reconciliation, billing and reports

```text
Item             Detail
Goal             Every payment matched every night, and every fee
                 calculated
Build            Reconciliation jobs that load the iBURAQ file
                 through each bank connector and match FacePal,
                 bank and iBURAQ records; breaks raised as EX-07;
                 fee and bank revenue share calculation; merchant
                 statements; Iceberg lakehouse with dbt models;
                 report generation for the dashboard
Done when        Milestone 2; a simulated day of 1 million payments
                 reconciles with seeded breaks all found
Human review     Finance lead, a pilot bank's reconciliation team
Depends on       I, L, U
```

> **Agent prompt.** Read docs/design/ Flow G and section 4.4, and docs/stages/V.md. Build services/reconciliation with Kotlin batch jobs and Spark for large files, using sim/iburaq's reconciliation file. Seed known breaks in test data and prove every one is found. Add dbt models for the reports listed in the BRD.

## Stages W to Z: hardening, approval, production and pilot

The last four stages prove FacePal is safe and fast enough, win the approvals, build production and roll out to real customers.

### W. Hardening: load, failure and security tests

```text
Item           Detail
Goal           Evidence that the targets hold under load and
               when things break
Build          k6 load tests to 2,000 payments per second across
               four cells; LitmusChaos experiments (pod, node,
               cell and site loss); failover drill between sites;
               backup restore drill; latency test between the
               three database locations; internal security tests
               (OWASP ASVS level 3 for the APIs, MASVS for the
               SDK); threat model review; fixes for everything
               found
Done when      Service level objectives met at 2,000 payments per
               second; site failover with no lost payment and
               recovery under 5 minutes; no open critical or high
               findings
Human review   Platform lead, security lead, solution architect
Depends on     V
```

> **Agent prompt.** Read docs/design/ section 4.12 and docs/stages/W.md. Write tests/load with k6 scenarios for the in-store flow, the online flow and refunds at the target rates. Write LitmusChaos experiments for each failure listed. Produce a report in docs/evidence/W-report.md with charts and every result against its target.

### X. External certification and approvals

```text
Item           Detail
Goal           Every outside party that must say yes has said yes
Item             Detail
Build            PMA approval pack: hosting plan, provider
                 contracts, Cloud Controls Matrix compliance
                 report, data flows, business continuity plan;
                 independent penetration test; liveness lab test of
                 the FaceReader against ISO/IEC 30107-3; iBURAQ
                 end-to-end tests with the pilot bank; PCI DSS
                 evidence if stage T is in scope; the bank's own
                 security and change approvals
Done when        Milestone 3: written PMA approval; penetration
                 test and lab reports with no open critical or high
                 findings; the pilot bank signs off its iBURAQ tests
Human review     Founder, solution architect, security lead, legal
                 counsel
Depends on       W, R
```

The agent helps here by drafting evidence documents from the repository (architecture, data flows, control lists, test reports). People own every submission and every conversation with the PMA, the lab and the bank.

> **Agent prompt.** Read docs/design/, docs/evidence/ and the PMA instructions summarised in docs/design/techstack.md. Draft docs/approvals/pma-pack/ with one file per requirement, each linking to the evidence that meets it. Mark every gap as TODO with an owner. Do not invent test results.

### Y. Production build and go-live readiness

```text
Item             Detail
Goal             Production at both sites, run by people who know
                 what to do when an alert fires
Build            Site A racked and built with the same make
                 targets; production at both sites; real HSM key
                 ceremonies with witnesses; private links to the
                 pilot bank; on-call rota and paging; runbooks for
                 every alert; status feed for banks; go-live checklist;
                 rollback plan
Item            Detail
Done when       A production smoke payment of a small amount
                between staff accounts at the pilot bank succeeds;
                every alert links to a runbook; on-call has run a
                game day
Human review    Platform lead, security lead, the pilot bank's
                change board
Depends on      E, F, W
```

> **Agent prompt.** Read docs/stages/Y.md. Generate a runbook in platform/runbooks/ for every Prometheus alert rule, using the template in platform/runbooks/_template.md. Write the go-live checklist as a Markdown task list with an owner per item. Do not touch production credentials; humans run the key ceremony and the production apply.

### Z. Pilot, then scale

```text
Item            Detail
Goal            Real customers paying with a look, safely, then
                more banks
Build           Rollout through the SDK settings: staff, then 1%,
                10%, 50% and 100% of the pilot bank's customers;
                daily review of fraud, failures and customer
                feedback; the first operations agents
                (investigation drafts, exception repair proposals)
                behind approval; post-pilot backlog; the second
                bank onboarded from its tenant file; a new cell
                added when a cell passes 60% of its tested peak
Done when       Milestone 4: 100% of the pilot bank's customers
                enabled; service level objectives met throughout
                an agreed observation period; wrongly declined
                genuine payments under 0.5%; no customer funds
                lost
Human review    Founder, the pilot bank, fraud lead
Depends on      X, Y
```

> **Agent prompt.** Read docs/stages/Z.md and the dashboard metrics. Each morning, summarise yesterday's pilot: volumes, approvals, declines by reason, face check results by group, exceptions and their state. Propose, never apply, changes to thresholds or rollout percentage, each with the evidence behind it.

## Definition of done and human sign-off

A task merges only when every item below is true. Most are checked by CI; the rest by the reviewer.

### Every pull request

Linked to its stage card and task number Tests written first and passing; coverage of changed lines at least 80% Contracts unchanged, or changed with an ADR and no breaking change Lint, static analysis, dependency and container scans clean No secrets, real data, face images or card numbers anywhere in the change Logs carry trace IDs and mask sensitive fields Money as decimal strings with currency; every write API idempotent Runbook or dashboard updated when behaviour or alerts change Reviewer has read the code, not only the summary the agent wrote

### Every stage

Every "Done when" item proven by a test or a recorded demo Stage card updated with what was built and what changed from the plan Decisions recorded in docs/adr/ Deployed to sandbox from Git with no manual steps Required human reviewers have approved

### Red zones: always a named expert, never the agent alone

```text
Area                Paths                          Who signs off         Why
Cryptography        services/*/crypto/ ,           Security lead and a   A subtle mistake
and keys            connector/ , SDK key code      cryptography          breaks every
                                                   reviewer              other control
Area               Paths                          Who signs off          Why
Payment state      services/transaction-          Solution architect     Decides whether
machine            engine/state/                  and security lead      money moves
                                                                         once, twice or
                                                                         never
FaceReader         sdk/facereader-core/ ,         ML lead and            Decides who can
models and         ml/                            security lead          pay and whether
thresholds                                                               attacks pass
Contracts          contracts/                     Solution architect     Every team and
                                                                         every bank
                                                                         builds against
                                                                         them
Infrastructure     infra/ ,                       Platform lead plus a   One change can
and policies       platform/security/             second engineer        expose a whole
                                                                         site
Production         Anything applied to            Change board; the      Real money and
                   production                     bank's change          real customers
                                                  process where it
                                                  applies
```

### Keeping agent sessions effective

Start each session with "Read CLAUDE.md and docs/stages/X.md" so the agent works from the same rules every time. Keep one task per session; start a fresh session for the next task rather than one long conversation. When the agent gets something wrong twice, add the lesson to the relevant CLAUDE.md so it does not happen again. Ask for a plan first on anything touching more than three files. Ask the agent to review its own pull request against this checklist before a person does.
