# FacePal: rules for coding agents

## What FacePal is
Face-approved payments. The bank keeps the money; FacePal proves who approved.
Face data never leaves the phone. Read docs/design/ before changing behaviour;
start with docs/design/solution-design.md, which maps every component to its folder.

Where things live: the transaction engine is `services/transaction-engine/` (state
machine in `.../state/`), the trust engine `services/trust-engine/`, payment requests
`services/payment-request/`, the FPID vault `services/fpid-vault/`, the bank connector
`connector/`, the phone SDKs `sdk/android/` and `sdk/ios/` (FaceReader in `sdk/facereader-core/`),
the POS plug-in `pos/`, checkout.js `web/checkout/`, simulators in `sim/`, pilot tools in `ops/pilot/`,
contracts in `contracts/`, stage cards in `docs/stages/`, decisions in `docs/adr/`.

## Stack
Kotlin on JDK 21 + Spring Boot for payment services; Go for edge and connector;
Python for ML; YugabyteDB, Redis, Kafka; Kubernetes; Terraform; Argo CD.

## Commands
make dev           start the local stack (simulators included)
make dev-check     report the health of every local service
make test          unit and contract tests (Kotlin, Go, contracts, policies)
make e2e           end-to-end sandbox payment (milestone 1)
make lint          formatters and static analysis
make new-service NAME=x LANG=kotlin|go   create a service from the template
make sdk-android   Android SDK and sample app (needs ANDROID_HOME)
make sdk-ios       iOS SDK rules and FaceReader package (Swift; Linux or macOS)
make pos           POS plug-in: core tests, Android lint, app, test terminal (needs ANDROID_HOME)
make checkout      checkout.js: types, 30 KB and SRI check, unit and Chromium tests
make facereader    FaceReader: evaluation harness, C++ core tests (also ASan/UBSan)
make risk-ml       risk model: features, training, model server, rollout (Python)
make load-risk     risk engine latency test with k6 (RATE=1000 is the stage gate)
make reports       statements and reports: dbt models on DuckDB against expected results
make test-scripts  the Windows admin and test scripts in scripts/windows (needs pwsh; ADR-0064)
make test-site     the project website in site/, published by GitHub Pages (ADR-0065)

## Always
- Start from the stage card in docs/stages/ and the contracts in contracts/.
- Write tests first; keep each pull request under ~400 lines.
- Money is a decimal string plus ISO 4217 currency. Never floats.
- Every write API takes an Idempotency-Key.
- Log with trace IDs; never log tokens, signatures, account references or PII.
  Field names to mask are listed in platform/logging/mask.yaml.
- Record every choice between options in docs/adr/ in the same change.

## Never
- Never add fields for face images or templates to any server API.
- Never store card numbers; use token references.
- Never put secrets in code, tests or config; use Vault references.
  Test keys are generated at test time, never committed.
- Never change contracts/ without a matching ADR.
- Never edit files under services/transaction-engine/state/ or any crypto code
  without flagging the pull request for security review.

## Red zones (named human expert signs off, see .github/CODEOWNERS)
contracts/ · services/*/crypto/ · services/transaction-engine/state/ ·
sdk/facereader-core/ · ml/ · connector/ · infra/ · platform/security/
