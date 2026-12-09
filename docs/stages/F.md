# Stage F: Security foundations

Status: Not started

Goal: Secrets, identities and signed software in place before any payment code

Depends on: E

Build: Vault with auto-unseal; cert-manager with an internal certificate authority; SPIRE workload identities; Kyverno policies (signed images only, no privileged pods, limits required); Falco; default- deny network policies; Keycloak for staff with hardware keys

Tasks:

- [ ] F.1 Argo CD apps for Vault, cert-manager, SPIRE, Kyverno, Falco
- [ ] F.2 Kyverno policies: signed images, no privileged pods, limits required
- [ ] F.3 Kyverno CLI tests in CI
- [ ] F.4 Default-deny network policies
- [ ] F.5 Keycloak realm for staff with hardware keys

Agent prompt:

```text
Read docs/design/techstack.md, Security stack. Add Argo CD applications for Vault, cert-manager, SPIRE, Kyverno and Falco under platform/security/. Write Kyverno policies and their tests with the kyverno CLI. Show a demo where an unsigned image is rejected. Do not generate or store any real keys.
```

Done when:

- [ ] An unsigned image is refused
- [ ] a pod gets a database password from Vault that expires
- [ ] a policy test suite runs in CI

Human review: Security lead

What was built and what changed from the plan:

_Filled in when the stage is done._
