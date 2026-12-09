# Stage K: FPID vault, tenants and device registry

Status: Not started

Goal: Customer records that hold references, never secrets

Depends on: F, H

Build: FPID records with field encryption through Vault Transit; device registry with public keys and attestation results; consent records; tenant service reading tenants/; enrolment and revocation APIs; deletion on switch-off

Tasks:

- [ ] K.1 FPID records with Vault Transit field encryption
- [ ] K.2 Device registry: public keys and attestation
- [ ] K.3 Consent records
- [ ] K.4 Tenant service reading tenants/
- [ ] K.5 Enrolment and revocation APIs
- [ ] K.6 Deletion on switch-off
- [ ] K.7 Database-dump test for plaintext references

Agent prompt:

```text
Read docs/design/ section 4.9 and docs/stages/K.md. Build services/fpid-vault with the enrolment and device revocation endpoints from payment-v1. Encrypt reference fields with Vault Transit. Add a test that scans a database export for plaintext references and fails if any are found.
```

Done when:

- [ ] A database dump shows no readable account references
- [ ] revoking a device makes its next approval fail within 1 second

Human review: Security lead, data protection officer

What was built and what changed from the plan:

_Filled in when the stage is done._
