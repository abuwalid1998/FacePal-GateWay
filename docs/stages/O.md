# Stage O: Bank connector and enrolment

Status: Not started

Goal: The real package a bank installs, replacing the stub from stage L

Depends on: J, L

Build: Go connector: receives verified instructions (JWT, ES256) over mutual TLS, checks the signature with JWKS and its local replay cache, calls the bank orchestrator through an adapter interface, returns results; forwards enrolment registrations and revocations; PKCS#11 to the bank's HSM; signed installer with sandbox and live modes

Tasks:

- [ ] O.1 Adapter interface and simulator adapter
- [ ] O.2 JWT verification with JWKS, replay cache by jti
- [ ] O.3 Enrolment registration and revocation forwarding
- [ ] O.4 PKCS#11 to the bank HSM
- [ ] O.5 Signed installer with sandbox and live modes

Agent prompt:

```text
Read docs/design/ section 4.10, the Plug and Play scripts in the FacePal design, and docs/stages/O.md. Build connector/ in Go with an Adapter interface for the bank orchestrator and a simulator adapter. Verify JWTs with JWKS from the gateway, reject replays by jti, and sign releases with cosign.
```

Done when:

- [ ] facepal-connector install --mode sandbox works on a clean Linux server
- [ ] a replayed instruction is refused
- [ ] the adapter passes the contract tests against the bank simulator

Human review: Security lead; a pilot bank's architects review the package

What was built and what changed from the plan:

_Filled in when the stage is done._
