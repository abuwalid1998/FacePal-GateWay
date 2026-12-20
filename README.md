<div align="center">

# 🙂 FacePal

### Pay with a look.

**Face-approved payments for Palestinian banks.**
The bank keeps the money. FacePal proves who approved. Your face never leaves your phone.

![Stages](https://img.shields.io/badge/stages-21%20of%2026%20built-2ea44f?style=for-the-badge)
![Milestone](https://img.shields.io/badge/milestone-M1%20sandbox%20payment-0969da?style=for-the-badge)
![Status](https://img.shields.io/badge/status-awaiting%20review-d29922?style=for-the-badge)

![Kotlin](https://img.shields.io/badge/Kotlin-JDK%2021-7F52FF?logo=kotlin&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-6DB33F?logo=springboot&logoColor=white)
![Go](https://img.shields.io/badge/Go-00ADD8?logo=go&logoColor=white)
![Swift](https://img.shields.io/badge/Swift-F05138?logo=swift&logoColor=white)
![C++17](https://img.shields.io/badge/C%2B%2B-17-00599C?logo=cplusplus&logoColor=white)
![TypeScript](https://img.shields.io/badge/TypeScript-3178C6?logo=typescript&logoColor=white)
![Python](https://img.shields.io/badge/Python-3776AB?logo=python&logoColor=white)
![YugabyteDB](https://img.shields.io/badge/YugabyteDB-FF6E42?logo=yugabytedb&logoColor=white)
![Kafka](https://img.shields.io/badge/Kafka-231F20?logo=apachekafka&logoColor=white)
![Kubernetes](https://img.shields.io/badge/Kubernetes-326CE5?logo=kubernetes&logoColor=white)
![Terraform](https://img.shields.io/badge/Terraform-844FBA?logo=terraform&logoColor=white)

[How it works](#-how-it-works) ·
[Architecture](#-architecture) ·
[What's in the box](#-whats-in-the-box) ·
[Quick start](#-quick-start) ·
[Progress](#-progress) ·
[Ground rules](#-ground-rules)

**Website:** [abuwalid1998.github.io/FacePal-GateWay](https://abuwalid1998.github.io/FacePal-GateWay/), the solution design scrolled component by component, the plans and how to apply (source in [`site/`](site/))

</div>

---

## ✨ The idea

A customer taps **Pay with FacePal**, looks at their phone, and their own bank sends the money over
**iBURAQ**, the Palestinian instant payment system. No card, no PIN, no picture sent anywhere.

| | |
|---|---|
| 🏦 **The bank keeps the customer** | Accounts, money and the final decision stay with the bank. FacePal never holds funds. |
| 🔐 **Proof, not pictures** | The phone sends a hardware-signed approval and a liveness evidence record. It never sends a face image or template. |
| 🪪 **Built on iDplus** | Enrolment builds on the PMA's national digital identity. |
| ⚡ **One look, about 1.5 s** | Face match, pulse (rPPG), and replay, deepfake and injection checks all run on the phone. |
| 🛒 **Everywhere you pay** | In store (NFC tap, QR or a push to your phone) and online (`checkout.js`). |

## 🔄 How it works

```mermaid
sequenceDiagram
    autonumber
    actor C as Customer
    participant POS as Till or checkout.js
    participant GW as FacePal gateway
    participant App as Bank app + FacePal SDK
    participant Bank as Customer's bank
    participant IB as iBURAQ

    POS->>GW: Create payment request (Idempotency-Key)
    GW-->>POS: Signed link (NFC tag, QR or push)
    C->>App: Tap or scan
    App->>GW: Verify the link, fetch the details
    App->>C: "Pay 87.50 ILS to Corner Shop?"
    C->>App: Look at the phone
    Note over App: FaceReader on the phone:<br/>match · pulse · replay · deepfake · injection
    App->>GW: Signed approval (hardware key) + liveness evidence
    GW->>GW: Trust engine + transaction engine
    GW->>Bank: Approved payment, through the bank connector
    Bank->>IB: Instant credit transfer
    IB-->>Bank: Settled
    Bank-->>GW: Confirmed
    GW-->>POS: ✅ Approved (signed webhook)
```

## 🏗 Architecture

```mermaid
flowchart LR
    subgraph Phone["📱 Customer's phone"]
        direction TB
        APP["Bank app"] --> SDK["FacePal SDK<br/>Android · iOS"]
        SDK --> FR["FaceReader<br/>C++17 core"]
        SDK --> KEY["Secure Enclave /<br/>StrongBox key"]
    end

    subgraph Merchant["🛍 Merchant"]
        direction TB
        TILL["POS plug-in"]
        WEB["checkout.js"]
    end

    subgraph FacePal["☁️ FacePal platform (cells)"]
        direction TB
        EDGE["Edge + cell router"] --> PR["Payment request"]
        EDGE --> MAPI["Merchant API"]
        PR --> TRUST["Trust engine"]
        TRUST --> TXN["Transaction engine"]
        TRUST --> VAULT["FPID vault"]
        TXN --> NOTIF["Notifications"]
        TXN -.-> KAFKA[("Kafka")]
        VAULT -.-> YB[("YugabyteDB")]
    end

    subgraph BankSide["🏦 The bank"]
        direction TB
        CONN["FacePal bank connector"] --> CORE["Core banking /<br/>orchestrator"]
        CORE --> IBQ["iBURAQ"]
    end

    SDK <--> EDGE
    TILL <--> EDGE
    WEB <--> MAPI
    TXN <--> CONN
```

Every component, its folder and its stage are mapped in
[docs/design/solution-design.md](docs/design/solution-design.md).

## 📦 What's in the box

| | Component | Where | Stack |
|---|---|---|---|
| 📜 | **Contracts**: OpenAPI, Avro events, signed challenge, ISO 20022 maps | [`contracts/`](contracts) | OpenAPI · Avro |
| 🌐 | **Edge and cell router** | [`platform/edge`](platform/edge) · [`services/cell-router`](services/cell-router) | Go |
| 🧾 | **Payment requests** | [`services/payment-request`](services/payment-request) | Kotlin · Spring |
| 🛡 | **Trust engine**: verifies approvals, devices and evidence | [`services/trust-engine`](services/trust-engine) | Kotlin · Spring |
| 🗄 | **FPID vault**: identities, devices, field encryption | [`services/fpid-vault`](services/fpid-vault) | Kotlin · Spring |
| ⚙️ | **Transaction engine**: the payment state machine | [`services/transaction-engine`](services/transaction-engine) | Kotlin · Spring |
| 🏪 | **Merchant API**: requests, refunds, webhooks | [`services/merchant-api`](services/merchant-api) | Kotlin · Spring |
| 🔔 | **Notifications**: push, webhooks, live updates | [`services/notifications`](services/notifications) | Go |
| 🚦 | **Risk engine**: rules, model, bands, holds, FF codes | [`services/risk-engine`](services/risk-engine) | Kotlin · Spring |
| 💠 | **Token service**: Visa and Mastercard network tokens, card payments through the acquirer, alone in the PCI segment | [`services/token-service`](services/token-service) | Go |
| 📈 | **Risk model**: features, LightGBM, KServe, rollout | [`ml/risk`](ml/risk) · [`ml/features`](ml/features) | Python · KServe |
| 🔌 | **Bank connector**: runs inside the bank | [`connector/`](connector) | Go |
| 📱 | **Phone SDKs** and sample bank apps | [`sdk/android`](sdk/android) · [`sdk/ios`](sdk/ios) | Kotlin · Swift |
| 👁 | **FaceReader**: on-device face, pulse and attack checks | [`sdk/facereader-core`](sdk/facereader-core) | C++17 · JNI · Swift |
| 🧪 | **Evaluation harness**, attack kit, model packaging | [`ml/`](ml) | Python |
| 💳 | **POS plug-in**: NFC tag, QR, push, slips | [`pos/`](pos) | Kotlin · Android |
| 🛒 | **checkout.js**: under 30 KB, SRI-pinned | [`web/checkout`](web/checkout) | TypeScript |
| 🎭 | **Simulators**: iBURAQ, banks, iDplus, push, card schemes and acquirer | [`sim/`](sim) | Go |
| 🏗 | **Infrastructure**: sites, cells, GitOps, security | [`infra/`](infra) · [`platform/`](platform) | Terraform · Helm · Argo CD |
| 🧭 | **End-to-end tests** and the card-number DLP scan | [`tests/e2e`](tests/e2e) · [`tests/dlp`](tests/dlp) | Go · Chromium |

## 🚀 Quick start

You need Docker, JDK 21, Go and Python 3. The phone and till targets also need the Android SDK
or Swift.

```bash
make dev          # the whole local stack, simulators included
```

```bash
make dev-check    # every local service, green or red
```

```bash
make e2e          # milestone 1: a sandbox payment, end to end
```

On Windows, the same jobs are `.bat` files in [`scripts/windows/`](scripts/windows/README.md):
`setup.bat` checks the tools, `prepare\prepare-<server>.bat` prepares each server, and `test.bat`,
`dev-up.bat` and `start-server.bat -All` do the rest.

<details>
<summary><b>All the make targets</b></summary>

| Command | What it does |
|---|---|
| `make test` | Unit and contract tests (Kotlin, Go, contracts, policies) |
| `make lint` | Formatters and static analysis |
| `make test-scripts` | The Windows scripts, checked with PowerShell 7 |
| `make test-site` | The project website in `site/`, checked statically and in Chromium |
| `make e2e` | End-to-end sandbox payments |
| `make sdk-android` | Android SDK and sample app (needs `ANDROID_HOME`) |
| `make sdk-ios` | iOS SDK rules and the FaceReader Swift package (Linux or macOS) |
| `make pos` | POS plug-in: core tests, Android lint, app, test terminal |
| `make checkout` | checkout.js: types, 30 KB and SRI check, unit and Chromium tests |
| `make facereader` | FaceReader: evaluation harness, packaging, C++ core (also ASan/UBSan) |
| `make risk-ml` | Risk model: features, training, model server, rollout (Python) |
| `make load-risk` | Risk engine latency test with k6 (`RATE=1000` is the stage gate) |
| `make new-service NAME=x LANG=kotlin\|go` | A new service from the template |
| `make help` | Everything else |

</details>

## 📈 Progress

The build follows a 26-stage plan, A to Z. Each stage has a card in [`docs/stages/`](docs/stages)
with its tasks, its "done when" checks, and a write-up of what was built.

```mermaid
flowchart LR
    M1(["🏁 M1<br/>sandbox payment"]):::done --> M2(["📱 M2<br/>phone pays in sandbox"]):::todo
    M2 --> M3(["✅ M3<br/>approved and tested"]):::todo
    M3 --> M4(["🚀 M4<br/>pilot at 100%"]):::todo
    classDef done fill:#2ea44f,color:#fff,stroke:#2ea44f
    classDef todo fill:#f6f8fa,color:#57606a,stroke:#d0d7de
```

| | Stage | | | Stage | |
|---|---|---|---|---|---|
| A | Architecture and repository | 🟢 | N | Notifications | 🟢 |
| B | Tooling and CI | 🟢 | O | Bank connector | 🟢 |
| C | Contracts | 🟢 | P | Phone SDK | 🟢 |
| D | Local dev stack | 🟢 | Q | POS and checkout | 🟢 |
| E | Environment as code | 🟢 | R | FaceReader | 🟢 |
| F | Security foundations | 🟢 | S | Risk engine and ML | 🟢 |
| G | Edge and gateway | 🟢 | T | Card tokens | 🟢 |
| H | Service template | 🟢 | U | Bank dashboard | 🟡 |
| I | Simulators | 🟢 | V | Reconciliation | 🟢 |
| J | Trust engine | 🟢 | W | Hardening | 🟡 |
| K | FPID vault | 🟢 | X | Approvals | 🟡 |
| L | Transaction engine | 🟢 | Y | Production | 🟡 |
| M | Merchant API | 🟢 | Z | Pilot and scale | 🟡 |

🟢 built, awaiting human review · 🟡 in progress · ⚪ not started.
"Built" means the code and tests are in; each stage's sign-off belongs to the named human
reviewers. The live tracker is [docs/stages/README.md](docs/stages/README.md).
Development is paused: [STATUS.md](STATUS.md) says where it stopped and where to start again.

## 🧭 Ground rules

FacePal moves real money and handles biometrics, so a few rules never bend. The full list is in
[CLAUDE.md](CLAUDE.md).

- 💰 **Money is a decimal string plus an ISO 4217 code.** Never a float.
- 🔁 **Every write API takes an `Idempotency-Key`.**
- 🙈 **No face images or templates in any server API.** Ever.
- 💳 **No card numbers.** Token references only.
- 🔑 **No secrets in code, tests or config.** Vault references; test keys are made at test time.
- 🪵 **Logs carry trace IDs, never tokens, signatures, account references or personal data.**
- 📝 **Every choice between options becomes an ADR** in [`docs/adr/`](docs/adr).

### 🚧 Red zones

These paths need a named human expert's sign-off (see `.github/CODEOWNERS`):

`contracts/` · `services/*/crypto/` · `services/transaction-engine/state/` ·
`sdk/facereader-core/` · `ml/` · `connector/` · `infra/` · `platform/security/`

## 📚 Read more

| | |
|---|---|
| 🗺 [Solution design](docs/design/solution-design.md) | Components, flows and the payment path. Start here |
| 🧑‍🤝‍🧑 [Customer journey](docs/design/customer-journey.md) | Enrolment, paying in store and online, after the payment |
| 🧰 [Tech stack](docs/design/techstack.md) | The technology behind each component |
| 📊 [Bank dashboard BRD](docs/design/dashboard-brd.md) | What banks see and do |
| 🗓 [Development plan](docs/design/development-plan.md) | Stages A to Z and the milestones |
| ⚖️ [Decision records](docs/adr) | 51 ADRs so far |
| 🧪 [Stage W evidence](docs/evidence/W-report.md) | Load, failure, database and security results against the targets, and where each was measured |

---

<div align="center">
<sub>Built stage by stage, with tests first. 🇵🇸</sub>
</div>
