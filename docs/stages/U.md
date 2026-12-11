# Stage U: Bank dashboard

Status: In progress (parts 1 to 3 of 4: ADR-0026, policy, Keycloak realm, BFF core; gateway-api; dashboard reads (ADR-0027) and web/dashboard with Overview, the live monitor over SSE, Transactions and the journey replay. Part 4 under way: exceptions in the transaction engine (ADR-0028); the Exceptions page with service-level countdowns, the allowed fixes and the approvals inbox, and the Overview's needs-attention panel; integration status (ADR-0029) with the Integrations page and the health strip; reports (ADR-0030): RP-01, 03, 04, 05, 30, 31 and 32 run on demand, watermarked, hashed and kept, with the Reports page and a print view; ADR-0031: role changes through Keycloak groups after a second administrator approves, a runtime database role that cannot change the audit log, audit forwarding to the bank's SIEM over syslog/TLS, and one signing key per bank with the actor-keys tool; ADR-0032: the BFF serves the pages with a strict CSP and security headers shared with the browser tests, migrations in a PreSync job, the OPA sidecar image, and one release per bank in its own namespace through the `dashboards` ApplicationSet and the edge's `dashboards` listener)

Goal: The console from the Bank Dashboard BRD, ready for bank staff

Depends on: L, N, S

Build: React front end and Kotlin backend-for-frontend; Keycloak sign-in; eleven roles with OPA policies; maker-checker; overview, live monitor with the transaction journey animation, transactions, face checks (scores only), fraud centre, exceptions EX- 01 to EX-10 with allowed fixes, 32 reports, integration status for PMA services, SDK and gateway; SSE live updates

Tasks:

- [ ] U.1 dashboard-bff with OPA roles and maker-checker
- [ ] U.2 Keycloak sign-in, eleven roles
- [ ] U.3 Modules in BRD order, one requirement ID per test
- [ ] U.4 Live monitor with the journey animation over SSE
- [ ] U.5 Exceptions EX-01 to EX-10 with allowed fixes
- [ ] U.6 Accessibility checks

Agent prompt:

```text
Read docs/design/dashboard-brd.md and contracts/openapi/gateway-v1.yaml. Build web/dashboard (React, TypeScript) and services/dashboard-bff (Kotlin). Enforce roles and maker- checker in the BFF with OPA, never in the browser. Build one module at a time in the BRD's order and turn each BRD requirement ID into a test name.
```

Done when:

- [ ] The BRD's acceptance tests pass
- [ ] an action that moves money cannot complete without a second approver
- [ ] accessibility checks pass

Human review: Product owner, a pilot bank's operations and fraud teams

What was built and what changed from the plan:

_Filled in when the stage is done._
