# FacePal TechStack and infrastructure setup

_Author: Amjad Khaliliah, Founder of FacePal and Solution Architect · ​Dec 9, 2026_

> Converted from the original PDF for agents and reviewers. Figures are not reproduced; their captions are kept. Tables are kept as fixed-width blocks.

## In short

FacePal runs on one portable stack: containers on Kubernetes, described entirely in code, deployed by GitOps to two sites with different risk exposure. The same setup scripts build sandbox, pre-production and production, so a new environment takes about a day and a new bank tenant about an hour of platform work.

```text
Layer                Main technology                        Why this choice
Hosting              Two sites: a PMA-approved data         PMA approval rules, latency to
                     centre in Palestine plus a cloud       banks, resilience
                     region (decision in section 3)
Infrastructure as    Terraform with OpenTofu-               Every network, cluster and HSM
code                 compatible modules                     defined in code and reviewed
Containers           Kubernetes (upstream, managed          Runs the same on-premises and
                     where available)                       in any cloud
Delivery             GitHub Actions, Argo CD, Argo          Git is the single source of truth;
                     Rollouts, Helm                         canary releases
Services             Kotlin on the JVM (Spring Boot) for    Strong typing for money logic,
                     payment services; Go for edge and      small fast binaries at the edge
                     connector; Python for ML
Data                 YugabyteDB (distributed SQL),          Zero data loss, cells, ordered
                     Redis, Apache Kafka, Apache            events
                     Iceberg lakehouse
Security             HSMs (Thales Luna or equivalent),      Keys in hardware, short-lived
                     HashiCorp Vault, cert-manager,         identities, signed software
                     SPIFFE/SPIRE, Kyverno, Sigstore
Observability        OpenTelemetry, Prometheus,             One open standard for metrics,
                     Grafana, Loki, Tempo                   logs and traces
Mobile and POS       Kotlin and Swift SDKs; TensorFlow      Native speed and the phone's
                     Lite and Core ML for the               secure hardware
                     FaceReader; Android POS SDK
AI and ML            PyTorch, LightGBM, MLflow, Feast,      Open tools, one registry, models
                     KServe                                 served inside each cell
```

Three choices carry the three goals:

1. Scalable: the backend is split into cells. Capacity grows by adding a cell, not by making one database bigger.

2. Easy to maintain: everything is code in Git, every service starts from the same template, and upgrades roll through sandbox, pre-production and production in the same order every time.

3. Easy to set up: one bootstrap command builds a site, Argo CD installs the rest from Git, and a bank is a configuration file, not a project.

## What has to be built

The infrastructure work splits into seven workstreams that take FacePal from empty accounts to a live pilot in about 38 weeks. Durations are planning estimates for a team of about 20 people.

```text
Workstream          What is built                          Done when
Sites and           Two sites, private networks,           Both sites reachable only through
network             firewalls, private links or IPsec to   the edge; bank links tested
                    each bank, DNS, edge protection
Platform            Kubernetes clusters per site, cell     A sample service deploys to every
                    layout, service mesh, ingress,         cell from Git
                    container registry
Data                YugabyteDB, Redis, Kafka per cell;     Failover between sites loses no
                    lakehouse; backups to a third          committed write
                    location
Security            HSM clusters, Vault, certificate       No secret in a file; every image
                    authority, workload identity, policy   signed and checked at deploy
                    engine, signed supply chain
Delivery            Pipelines for services, SDK, POS       One merge reaches sandbox
                    plug-in, models and infrastructure     without a manual step
Observability       Metrics, logs, traces, SIEM,           Every service has dashboards and
                    alerting, status page                  paging alerts from day one
Bank onboarding     Signed bank connector package,         A pilot bank completes sandbox
kit                 sandbox tenant, test data,             tests on its own
                    certification test suite
```

build roadmap · 5 phases, 3 gates, weeks 1 to 38

Phases overlap so that payment services start on the sandbox as soon as the core platform can host them; production waits for the PMA's approval at week 30.

### Team for the build

```text
Role                                        People   Main work
Platform and site reliability               4        Sites, Kubernetes, delivery, observability
```

engineers

```text
Security engineers                          2        HSM, Vault, identity, policy, supply chain,
                                                     PMA evidence
Backend engineers                           6        Services 07 to 17, bank connector
Mobile engineers                            4        Android and iOS SDK, FaceReader runtime,
                                                     POS plug-in
ML engineers                                2        Face models, risk models, ML platform
Data engineer                               1        Lakehouse, reports, reconciliation jobs
QA and performance engineers                2        Test automation, load and failover tests
Solution architect                          1        Design authority, bank and PMA technical
                                                     liaison
```

## Infrastructure overview

The recommended layout is two active sites with different threat exposure: Site A in a PMA-approved co-location data centre in Palestine, close to the banks, and Site B in a cloud region outside the Gulf. A small third location holds encrypted backups and the database's tie-breaking replica.

site layout · two active sites, banks, third location

Both sites run the same cells and serve live traffic; the third location only stores backups and casts the database's tie-breaking vote.

### What the PMA rules require

Payment service companies need the PMA's prior written approval before using cloud for critical systems or confidential data, and must keep critical systems available at least 99.9% with a tested disaster recovery site (PMA Instructions No. 3 of 2022). The primary and disaster recovery sites must differ in their exposure to the same threats, and the contract must name where data is stored (PMA Instructions No. 3 of 2022). A specialised firm must report compliance against the Cloud Controls Matrix or a PMA-approved equivalent; penetration tests run at least yearly.

Banks follow the same approach under PMA Instructions No. 6 of 2022, which applies when a bank hosts any FacePal part, such as the bank connector.

The rules do not force data to stay inside Palestine, but they require approval, agreed locations and a legal opinion when the provider is abroad. FacePal designs for the strictest reading: payment data stays at Site A and Site B only, and face data never leaves the phone.

### Why two different kinds of site

In 2026, strikes hit three AWS data centres in the UAE and Bahrain, taking out two of the three availability zones in the UAE region; banks and payment platforms there reported outages (TeleGeography). A single region, or two regions in the same area, is therefore not enough for a payment service. Splitting FacePal between a local data centre and a distant cloud region means one event cannot take out both.

### Hosting options

```text
Option                   Site A         Site B         Strengths             Weaknesses
1. Hybrid                Co-location    Cloud          Lowest latency        Two operating
(recommended)            in Palestine   region in      to banks;             models; local
                                        Europe         different             hardware to buy
                                                       threats; cloud
                                                       elasticity for Site
                                                       B
2. Two cloud             Cloud          Second         Fastest to build;     PMA approval for
regions, two             region in      provider,      no hardware           both; Gulf regions
providers                the region     Europe                               shown vulnerable
                                                                             in 2026
3. Two local data        Co-location    Second co-     Data fully in         Both sites share
centres                  in Palestine   location in    country               local risks such as
                                        Palestine                            power and
                                                                             network cuts
```

### Inside each site

```text
Element             Design
Network             Separate networks for edge, services, data and
                    HSM; only the edge is reachable from outside
Element              Design
Bank links           Private circuits or IPsec tunnels to each bank
                     connector, with mutual TLS on top
Cells                Each site runs the same cells; a bank tenant and its
                     accounts map to one cell
Replication          Synchronous between sites for payment data (zero
                     data loss); asynchronous to the backup location
Environments         Sandbox, pre-production and production in
                     separate accounts or racks, each with its own keys
```

## Tech stack behind each component

Every component below uses the shared platform (Kubernetes, Vault, OpenTelemetry, Argo CD) unless it runs on a phone, a terminal or a bank's site. Component numbers match the FacePal solution design.

```text
No.      Component          Language and          Data and          Runs on         Key libraries and
                            framework             messaging                         services
01       Bank mobile app    Bank's own (Kotlin,   Bank's back end   Customer        Android App Links,
                            Swift)                                  phone           iOS Universal Links
02       FacePal SDK        Kotlin (Android),     Encrypted local   Inside the      OkHttp and
                            Swift (iOS)           storage           bank app        URLSession with
                                                                                    pinning, Play
                                                                                    Integrity, App Attest
03       FaceReader         C++ core with         Template in       Phone neural    TensorFlow Lite with
                            Kotlin and Swift      encrypted         processor       NNAPI and GPU
                            bindings              storage                           delegates, Core ML,
                                                                                    CameraX,
                                                                                    AVFoundation
04       Secure key store   Platform APIs         Secure Enclave,   Phone           CryptoKit, Android
                                                  StrongBox         hardware        Keystore with key
                                                                                    attestation
05       POS FacePal        Kotlin on Android     Local queue for   Acquirer        Terminal vendor SDK,
         plug-in            POS                   offline slips     terminals       NFC NDEF, ZXing for
                                                                                    QR
06       Checkout and       TypeScript            YugabyteDB        Merchant site   Subresource
         merchant API       (checkout.js);                          and FacePal     integrity, OpenAPI
                            Kotlin service                          cells           3.1, HMAC webhooks
No.   Component         Language and          Data and          Runs on        Key libraries and
                        framework             messaging                        services
07    Edge and API      Envoy; Go plug-ins    Redis for rate    Edge zone of   Cloud or appliance
      gateway                                 limits            each site      WAF, cert-manager,
                                                                               OAuth 2.0
                                                                               introspection
08    Payment request   Kotlin, Spring Boot   Redis (live       Every cell     JOSE (Nimbus) for
      service                                 requests),                       ES256 links
                                              YugabyteDB
09    Trust engine      Kotlin, Spring Boot   Redis replay      Every cell     HSM client
                                              store                            (PKCS#11),
                                                                               attestation verifiers
10    Fraud and risk    Kotlin service        Feast on Redis,   Every cell     LightGBM via KServe,
      engine            calling Python        Kafka                            rules in Drools or a
                        model servers                                          simple DSL
11    Transaction       Kotlin, Spring Boot   YugabyteDB,       Every cell     Debezium for the
      engine                                  Kafka through                    outbox, Resilience4j
                                              outbox
12    FPID vault        Kotlin                YugabyteDB        Every cell     Vault Transit backed
                                              with field                       by the HSM
                                              encryption
13    Token service     Kotlin                YugabyteDB in a   Isolated PCI   Visa VTS and
                                              PCI segment       zone           Mastercard MDES
                                                                               clients
14    Notification      Go                    Kafka, Redis      Every cell     FCM and APNs
      service                                                                  HTTP/2 clients, SSE
15    Event backbone    Apache Kafka          Kafka with        Every cell     Avro schemas,
                        (Strimzi operator)    schema registry                  MirrorMaker 2 to Site
                                                                               B
16    Reconciliation    Kotlin batch jobs;    YugabyteDB,       Shared data    Argo Workflows
      and billing       Spark for large       Iceberg           zone           schedules
                        files
17    Data and          SQL on Trino; Spark   Apache Iceberg    Shared data    dbt for models,
      reporting                               on object         zone           Superset for internal
                                              storage                          analysis
18    ML platform       Python, PyTorch,      Feast, Iceberg,   Separate       MLflow registry,
                        LightGBM              object storage    training       Kubeflow Pipelines,
                                                                cluster with   Evidently
                                                                GPUs
19    Security          Platform              HSM, Vault        Both sites     Thales Luna HSM or
      services                                storage                          equivalent, Vault,
                                                                               cert-manager, SPIRE
No.     Component          Language and          Data and         Runs on          Key libraries and
                           framework             messaging                         services
20      Observability      Platform              Prometheus,      Both sites       OpenTelemetry
                                                 Loki, Tempo                       Collector, Grafana,
                                                                                   Alertmanager, Wazuh
                                                                                   or a managed SIEM
21      Bank dashboard     TypeScript, React;    Reads gateway    Shared           Keycloak for staff
                           Kotlin backend-for-   API v1 and SSE   operations       sign-in, OPA for roles
                           frontend                               zone
22      Agentic AI         Python and            Kafka,           Shared           MCP servers, OPA
        platform           TypeScript            YugabyteDB       operations       guardrails, LLM
                                                                  zone             gateway with audit
23      FacePal bank       Go, single            Local SQLite     Bank data        PKCS#11 to the bank
        connector          container             replay cache     centre           HSM, cosign-verified
                                                                                   installer
24 to   Bank, PMA and      Owned by others       ISO 20022,       Their own        FacePal adapts
31      external systems                         scheme APIs      sites            through the
                                                                                   connector and token
                                                                                   service
```

## Platform layer

The platform gives every service the same home: a Kubernetes namespace in each cell, a network identity, secrets on demand and a deployment pipeline. Product teams never build infrastructure by hand.

```text
Need                      Technology                             How it is used
Infrastructure as         Terraform (OpenTofu-                   One module per building block:
code                      compatible), Terragrunt for            network, cluster, HSM link,
                          environments                           database, bucket; plans
                                                                 reviewed in pull requests
Kubernetes at Site        Upstream Kubernetes installed          Three control-plane nodes per
A                         with Cluster API on bare metal, or     cluster; one cluster per
                          Red Hat OpenShift if the data          environment
                          centre prefers a supported
                          distribution
Kubernetes at Site        The cloud's managed Kubernetes         Same Helm charts and policies
B                         (EKS, AKS or GKE)                      as Site A
Need                 Technology                            How it is used
Configuration of     Argo CD with ApplicationSets          Each cluster pulls its desired
clusters                                                   state from Git; drift is corrected
                                                           automatically
Packaging            Helm charts from one shared           A service adds a values file, not a
                     service chart                         new chart
Service mesh         Istio in ambient mode, or Linkerd     Mutual TLS between every pair
                                                           of services, retries, traffic
                                                           splitting for canaries
Ingress and edge     Envoy Gateway behind the WAF;         Routes each bank and phone to
                     global DNS with health checks         a healthy site and the right cell
Autoscaling          Horizontal Pod Autoscaler and         Pods follow load within seconds;
                     KEDA (scales on Kafka lag and         nodes follow pods
                     request rate); Karpenter or
                     Cluster Autoscaler at Site B
Container registry   Harbor at Site A, replicated to the   Images scanned and signed
                     cloud registry at Site B              before they can be pulled
Workload identity    SPIFFE/SPIRE                          Each pod gets a short-lived
                                                           identity; no shared passwords
                                                           between services
Policy               Kyverno admission policies            Only signed images, no
                                                           privileged pods, resource limits
                                                           required
```

### Repositories

```text
Repository            Holds
facepal-infra         Terraform modules and per-environment settings
facepal-platform      Argo CD applications, cluster add-ons, policies,
                      dashboards
facepal-services      One folder per service, all built from the same
                      service template
facepal-sdk           Android and iOS SDK and the FaceReader core
facepal-connector     Bank connector and its installer
Repository              Holds
 facepal-ml             Training pipelines, feature definitions, model cards
 facepal-tenants        One configuration file per bank tenant
```

## Data layer

Payment data lives in a distributed SQL database that keeps three copies in three locations, so losing any one location loses no committed payment. Everything else (caches, events, analytics) can be rebuilt from it.

```text
Store              Technology                Holds                        Copies and recovery
Transactional      YugabyteDB                Transactions, FPID           Replication factor 3
database           (PostgreSQL-              records, devices,            across Site A, Site B
                   compatible, Apache        merchants, tenants           and the tie-breaker;
                   2.0); CockroachDB is                                   point-in-time restore
                   the alternative
Cache and live     Redis (Redis Operator     Live payment requests,       Per cell, replicated in-
state              or the cloud's            idempotency keys,            site; safe to lose,
                   managed Redis)            replay store, rate limits,   rebuilt from the
                                             online features              database
Event log          Apache Kafka on           Payment, risk, device        3 brokers per cell;
                   Strimzi, KRaft mode       and refund events            MirrorMaker 2 to the
                                                                          other site; 7-day
                                                                          retention, longer in
                                                                          the lakehouse
Schema             Apicurio or               Avro schemas for every       Backward-
registry           Confluent-compatible      event                        compatible changes
                   registry                                               only
Lakehouse          Apache Iceberg            Pseudonymised history        Versioned tables;
                   tables on object          for reports and model        copies at both sites
                   storage (MinIO at Site    training
                   A, the cloud's object
                   store at Site B)
Backups            Database backups          Full daily, incremental      Third location;
                   plus Velero for cluster   hourly, encrypted with       restore tested every
                   state                     HSM-held keys                month
```

### How zero data loss is kept

1. Each cell's database leaders sit at the site serving that cell.

2. A write commits when two of the three copies have it, so every commit already exists outside the site that wrote it.

3. The remote acknowledgement adds roughly one network round trip per write. The design budget is 300 ms for all gateway work, and load tests must confirm it holds.

4. If the round trip proves too slow, the fallback is zero loss within a site plus asynchronous copies between sites with a loss window of under 5 seconds. That change needs the PMA's agreement because it alters the recovery point.

### Data rules built into the stores

```text
Rule                        How it is enforced
No face data on servers     The API schema has no field for images or
                            templates; payloads with them are rejected at the
                            edge
No card numbers             Only token references outside the PCI zone; data
                            loss prevention scans on logs
Tenant separation           Every row carries a bank tenant ID; row-level
                            security in the database and the lakehouse
Field encryption            FPID references encrypted with keys from Vault
                            Transit, backed by the HSM
Retention                   Lifecycle jobs delete or archive by data type, as set
                            in the solution design's data table
```

## Mobile, POS and web stack

The parts outside FacePal's data centres are built to be small, signed and easy for banks and acquirers to drop in.

```text
Part               Stack                     Packaging and update       Notes
Android SDK        Kotlin, Coroutines,       Signed AAR in a            Minimum Android
                   CameraX, Android          private Maven              version set with the
                   Keystore with             repository                 pilot banks after a
                   StrongBox                                            device survey
Part                Stack                      Packaging and update      Notes
iOS SDK             Swift, AVFoundation,       Signed XCFramework        Minimum iOS version
                    CryptoKit, Keychain        through Swift Package     set the same way
                                               Manager
FaceReader          C++17 shared by both       Shipped inside the        Quantised models
core                platforms; models in       SDK; models signed        keep the SDK small and
                    TensorFlow Lite            and checked at load       fast on mid-range
                    (Android) and Core ML                                phones
                    (iOS)
SDK settings        Remote configuration       Thresholds, rollout       Cached on the phone;
                    from the gateway,          percentage and kill       never weaker than the
                    signed by FacePal          switch per bank           built-in minimums
POS plug-in         Kotlin app for Android     Installed through the     Uses the terminal's
                    POS terminals              acquirer's terminal       NFC reader to present
                                               management system         an NDEF tag; prints
                                                                         through the vendor
                                                                         SDK
Web                 TypeScript, no             Versioned files on a      Opens the bank app on
checkout            framework, under 30        CDN with                  phones, shows a QR on
                    KB as a target             subresource integrity     computers
                                               hashes
Merchant API        Generated from the         npm, PyPI and Maven       Same contract drives
clients             OpenAPI 3.1 contract       packages                  tests and
                                                                         documentation
```

### Device testing

```text
Test                        Tooling
Unit and UI tests           JUnit, Espresso, XCTest
Real-device runs            A device lab with the most common phones in
                            Palestine, plus a cloud device farm
FaceReader accuracy         Labelled test sets run on every model change;
                            results split by age, skin tone and head covering
Attack tests                Printed photos, screens, masks and deepfake
                            videos replayed against each release, before the
                            external lab test
```

## AI and ML stack

Models are trained in a separate cluster, approved in one registry, and served inside each cell so the risk score never leaves the site handling the payment.

```text
Stage                    Technology                         Notes
Feature definitions      Feast                              One definition serves training
                                                            (from Iceberg) and live scoring
                                                            (from Redis), so the two never
                                                            drift apart
Training pipelines       Kubeflow Pipelines on a GPU        Face models in PyTorch; risk
                         node pool                          models in LightGBM
Experiment tracking      MLflow                             Every model has an owner, a
and registry                                                model card, test results and an
                                                            approval record
Conversion for           PyTorch to ONNX, then              Accuracy checked again after
phones                   TensorFlow Lite and Core ML,       conversion
                         with quantisation
Serving in the cloud     KServe with the LightGBM           p95 under 100 ms for the whole
                         runtime, two replicas per cell     risk decision
Rollout                  Shadow, then canary through        One-click rollback to the
                         Argo Rollouts, then live           previous model
Monitoring               Evidently for drift; fairness      Alerts feed the same on-call as
                         reports per group                  services
Agents                   Python agents behind an LLM        Agents draft and propose;
                         gateway that logs every prompt     people approve anything that
                         and tool call; tools exposed as    moves money
                         MCP servers; OPA policies limit
                         what each agent may do
```

Training data is pseudonymised before it reaches the ML cluster. Face models train on licensed and consented datasets only, never on customer faces, because templates and images do not leave customers' phones.

## Security stack

Keys live in hardware, identities expire in hours, and nothing runs unless it was built by FacePal's pipeline and signed.

```text
Control              Technology                          Rule
Hardware security    Thales Luna Network HSM 7 or        Signing keys for request links
modules              Entrust nShield at Site A; the      and bank instructions, FPID
                     cloud's HSM service at Site B;      master keys, token keys; never
                     FIPS 140-3 Level 3                  exported
Secrets              HashiCorp Vault (or OpenBao),       Database passwords issued per
                     auto-unsealed by the HSM            pod and expire; no secret in Git,
                                                         images or environment files
Certificates         cert-manager with an internal       Mutual TLS for banks, terminals
                     certificate authority rooted in     and services; renewal alerts 30
                     the HSM                             days ahead
Workload identity    SPIFFE/SPIRE                        Services prove who they are
                                                         with short-lived certificates
Staff access         Keycloak single sign-on with        Just-in-time access with
                     hardware security keys; Teleport    approval; every session
                     for access to servers and           recorded
                     databases
Policy               Kyverno at deploy time; OPA for     Unsigned images refused;
                     application decisions               dashboard roles and maker-
                                                         checker enforced in one place
Supply chain         Sigstore cosign signatures,         The bank connector and SDK
                     SBOMs from Syft, scanning with      ship with signatures banks can
                     Trivy and Grype, SLSA level 3       verify
                     build provenance
Runtime protection   Falco on every node                 Alerts on unexpected
                                                         processes, shells or network
                                                         calls
Network              Default-deny network policies;      Only the edge accepts outside
                     separate HSM and data               traffic
                     networks; DDoS protection at
                     the edge
Monitoring and       SIEM (Wazuh or a managed            24-hour monitoring; incident
response             service) fed by audit logs, Falco   runbooks; PMA notified of cyber
                     and the WAF                         events as its rules require
 Control              Technology                          Rule
 Testing              Yearly external penetration test;   Results filed with the PMA as
                      quarterly vulnerability scans;      part of the yearly submission
                      liveness lab tests for the
                      FaceReader
```

## Observability and operations stack

Every service emits the same three signals through OpenTelemetry from its first deployment, so on-call engineers can follow one payment from the tap to iBURAQ in a single trace.

```text
Signal or job       Technology                           Kept for
Metrics             Prometheus with Thanos or            13 months
                    Grafana Mimir for long-term
                    storage
Logs                Grafana Loki; audit logs also        90 days searchable; audit logs
                    copied to write-once storage         per PMA retention
Traces              Grafana Tempo; trace ID carried      14 days
                    from the SDK to the bank
                    connector
Dashboards          Grafana, one standard board per      Versioned in Git
                    service plus payment-flow boards
Alerts and paging   Alertmanager to an on-call tool      Alerts tied to service level
                    (Grafana OnCall or PagerDuty)        objectives, not raw thresholds
Synthetic checks    Blackbox exporter and scripted       Catches failures before
                    test payments in sandbox every       customers do
                    minute
Status for banks    Status feed into the bank            Live
                    dashboard's Integrations page
Incidents and       Runbooks in the facepal-             Reviewed after every incident
runbooks            platform repository, linked from
                    each alert
```

### Service level objectives

```text
Objective                             Target
Backend availability                  99.99% monthly
Risk decision                         p95 under 100 ms
Gateway work per payment              p95 under 300 ms
Tap to Approved                       median under 6 s
Unknown iBURAQ status resolved        99% within 60 s
```

The 99.99% objective is stricter than the PMA's 99.9% minimum, which allows about 8 hours 46 minutes of downtime a year; 99.99% allows about 53 minutes.

## CI/CD and release

A change reaches production only through Git: a pull request, automated checks, a signed build and a staged rollout that stops itself if error rates rise.

### Path of a backend change

1. Engineer opens a pull request; a second engineer reviews it.

2. GitHub Actions (self-hosted runners inside Site A) runs unit tests, contract tests against the OpenAPI and event schemas, static analysis and dependency scans.

3. The image is built once, given an SBOM and build provenance, signed with cosign and pushed to Harbor.

4. A bot updates the image tag in facepal-platform ; Argo CD deploys it to sandbox, then pre-production after end-to-end and load tests pass.

5. Production uses Argo Rollouts: 5% of traffic in one cell, then 25%, then all cells, with automatic rollback when error rate or latency breaches the service level objective.

6. Database changes run as backward-compatible migrations (Flyway) before the code that needs them.

### Release paths by type

```text
What changes       Pipeline                 Rollout                   Who approves
                                                                      production
Backend            GitHub Actions, Argo     Canary by cell            Service owner;
service            CD, Argo Rollouts                                  change board for
                                                                      payment-path
                                                                      services
Infrastructure     Terraform plan in the    Sandbox, pre-             Platform lead plus a
                   pull request; apply by   production,               second reviewer
                   pipeline only            production
Android and        Gradle and Xcode         Banks pull the new        FacePal release
iOS SDK            builds, Fastlane for     version; remote rollout   manager and each
                   signing and              from 1% to 100% per       bank
                   publishing               bank
FaceReader         Kubeflow, MLflow,        With the SDK; can be      Model risk owner
models             signed package           switched back
                   inside an SDK release    remotely
Risk models        Kubeflow, MLflow,        Shadow, canary, live      Model risk owner and
                   KServe                                             fraud lead
Bank connector     Signed container and     Bank installs in          The bank's change
                   installer                sandbox, then live        process
Tenant settings    Pull request in          Immediate, audited        Bank's approver
                   facepal-tenants or
                   the dashboard with
                   maker-checker
```

Freeze windows apply around salary days and holidays, when payment volume peaks.

## How it scales

FacePal scales by adding identical cells, each sized for a fixed load, so growth never depends on one database or one cluster getting bigger. Launch capacity is 2,000 payments per second across four cells, far above today's national volume: iBURAQ carried about 250,000 transfers in all of 2024 (Central Banking).

### Three levels of scaling

```text
Level      What grows                  Trigger                     Time to add
Pods       More copies of a service    CPU, request rate or        Seconds
           inside a cell               Kafka lag (HPA and KEDA)
Nodes      More machines under a       Pods waiting for room       Minutes at Site B; spare
           cluster                     (Karpenter at Site B;       servers kept racked at
                                       spare pool at Site A)       Site A
Cells      A new slice with its own    A cell above 60% of its     About a day, from the
           services, database,         tested peak for a week      cell template
           cache and event log
```

### Cell sizing (design assumptions to confirm in load tests)

```text
Item per cell         Sizing
Tested peak           1,000 payments per second
Planned load          Up to 500 payments per second, leaving half as
                      headroom
Application nodes     6 nodes of 16 vCPU and 64 GB per site
Database              3 YugabyteDB nodes (one per location) of 16 vCPU,
                      64 GB and NVMe storage
Kafka                 3 brokers, 24 partitions per main topic
Redis                 3-node replicated set
```

### What keeps each layer horizontal

Services hold no state, so any copy can serve any request in its cell. The cell router maps each bank tenant and account to one cell; a large bank can span several cells by account range. Kafka topics are partitioned by account, so ordering holds while throughput spreads across partitions. Database tables are split by tenant and account, so a cell's data never needs another cell.

Shared services outside the cells (dashboard, reporting, ML training) read from Kafka and the lakehouse, never from a cell's database, so heavy reports cannot slow payments.

### Adding a bank

A new bank is a tenant file in facepal-tenants : its ID, its connector endpoint, certificate references, limits and its cell. Argo CD applies it, and the cell router starts sending that bank's traffic once its certification tests pass. No new infrastructure is needed until a cell is full.

## How it stays easy to maintain

Maintenance stays small because there is one way to do each thing, and that way is written down as code.

```text
 Practice                          What it means day to day
 One service template              Every new service starts from the same template
                                   with logging, tracing, health checks, security
                                   settings and Helm values built in
 Few technologies                  Kotlin for payment services, Go for edge and
                                   connector, Python for ML; one database, one
                                   cache, one event log
 Managed operators                 Strimzi runs Kafka, the YugabyteDB operator runs
                                   the database, cert-manager renews certificates;
                                   people do not patch these by hand
 Upgrades on a calendar            Kubernetes, operators and base images upgraded
                                   every quarter, sandbox first; Renovate opens
                                   dependency updates automatically every week
 Same order every time             Sandbox, then pre-production, then one
                                   production cell, then the rest
 Drift is impossible to keep       Argo CD reverts manual changes to clusters;
                                   Terraform plans run nightly and report drift
 Clear ownership                   Each service has an owning team, an on-call rota
                                   and a runbook; the owner is in the service's
                                   metadata
 Contracts first                   OpenAPI and event schemas checked in CI, so one
                                   team cannot break another silently
Practice                             What it means day to day
Tests that prove recovery            Monthly backup restore, quarterly site failover,
                                     chaos tests in pre-production with LitmusChaos
Documentation beside the code        Runbooks, architecture decisions and model cards
                                     live in the repositories and are reviewed like code
```

### Who runs what after launch

```text
Team                        Size   Owns
Platform and reliability    4      Sites, clusters, data services, delivery,
                                   observability, on-call for the platform
Security operations         2      HSM, Vault, identity, SIEM, testing and PMA
                                   evidence
Product engineering         10     Services, SDK, POS plug-in, connector; on-call for
                                   their own services
ML operations               2      Models, drift and fairness monitoring
```

Team sizes are estimates for the first year of operation.

## How easy it is to set up

Once the hardware and accounts exist, a full environment comes up from Git in about one working day, and most of that is waiting for automated checks. The same six commands build sandbox, pre-production and production.

### Before the first command (one-off)

```text
Item                                                    Lead time (estimate)
PMA approval of the hosting plan and provider           Several weeks; start first
```

contracts

```text
Site A rack space, servers, HSMs and network            6 to 10 weeks for delivery and
circuits                                                installation
Site B cloud accounts, organisation policies and        1 to 2 days
```

billing

```text
Item                                                Lead time (estimate)
Domain names, certificate authority root            1 day
```

ceremony in the HSM

```text
Private links or IPsec tunnels to each pilot bank   2 to 4 weeks per bank, on the bank's
                                                    side
```

### Building an environment

```bash
# 1. Get the code and pick the environment and site
git clone git@github.com:facepal/facepal-infra.git && cd facepal-infra
export ENV=sandbox SITE=site-b
# 2. Build the site: networks, Kubernetes, registry, HSM link, object storage (Terraform)
make site ENV=$ENV SITE=$SITE
# 3. Hand the cluster to GitOps: Argo CD installs mesh, policies, operators and observability from Git
make gitops ENV=$ENV SITE=$SITE
# 4. Start Vault with HSM auto-unseal and load access policies
make vault ENV=$ENV SITE=$SITE
# 5. Create the first cell from the cell template (services, database, Redis, Kafka)
make cell ENV=$ENV CELL=cell-01
# 6. Prove it works: a test payment from a simulated phone to the iBURAQ simulator
make smoke ENV=$ENV CELL=cell-01
```

Each make target wraps the real tools (Terraform, kubectl, Argo CD, Vault) so every engineer runs the same steps with the same versions, pinned in a tools container.

### Adding a bank tenant

```yaml
# facepal-tenants/production/bank-ps-001.yaml
tenant: BANK-PS-001
displayName: Example Bank
cell: cell-01
connector:
  endpoint: https://facepal-connector.bank.example/instructions
  clientCertRef: vault:pki/bank-ps-001
limits:
  perPayment: "1000.00"
  perDay: "3000.00"
  currency: ILS
sdk:
  minVersion: 1.0.0
  rolloutPercent: 1
  fallback: bank-confirmation
risk:
  bands: default
```

The tenant file goes through a pull request with two approvals. After merge, Argo CD applies it, the gateway issues the bank's sandbox credentials, and the bank runs the certification suite. Limits shown are examples; each bank sets its own within the caps the PMA sets.

### Typical timings

```text
Task                                         Time
New environment at Site B from empty         About 1 day
```

account

```text
New environment at Site A once hardware is   1 to 2 days
```

racked

```text
New cell in an existing environment          About 1 day including load test
New bank tenant (FacePal side)               About 1 hour plus review
Bank's own integration and certification     6 to 10 weeks, as in the solution design's
                                             onboarding plan
```

## Sizing, open decisions and sources

### Starting size per environment (estimates)

```text
Environment      Sites         Cells    Application nodes       Database     Purpose
                                                                nodes
Sandbox          Site B only   1        3                       3 (one       Bank and merchant
                                                                location)    integration, demos
Pre-             Site A and    1        6 per site              3 (three     Load, failover and
production       Site B                                         locations)   certification tests
Production       Site A and    4        24 per site             12 (three    Live payments, 2,000 per
                 Site B                                         locations)   second
ML training      Site B        n/a      4 CPU nodes plus 2      Uses the     Model training, kept apart
                                        GPU nodes               lakehouse    from payments
```

### Open decisions

```text
Decision                          Options                                   Needed by
Hosting option and                Hybrid (recommended), two clouds,         Before the PMA
providers                         or two local sites                        approval request
Site A data centre                Shortlist of Tier III co-location         Week 2
                                  providers in Palestine
Site B region                     A European region of a major cloud        Week 2
                                  provider
Distributed SQL                   YugabyteDB (recommended) or               Week 6
product                           CockroachDB, after a latency test
                                  between the three locations
HSM vendor                        Thales Luna or Entrust nShield,           Week 4
                                  matching what partner banks use
Kubernetes distribution           Upstream with Cluster API, or             Week 4
at Site A                         OpenShift with vendor support
Recovery point between            Zero loss (synchronous) or under 5        After load tests, with
sites                             seconds (asynchronous)                    the PMA
```

### Sources

PMA Instructions No. 3 of 2022, Regulating the Information Technology Environment (payment service companies) PMA Instructions No. 6 of 2022, Regulating the Information Technology Environment (banks) TeleGeography, War in the Middle East, Damaged Data Centers, and Cloud Disruptions, April 2026 Central Banking, Payment services development: Montran (iBURAQ volumes) FacePal solution components and end-to-end design, version 1.0, December 2026
