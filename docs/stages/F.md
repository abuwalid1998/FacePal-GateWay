# Stage F: Security foundations

Status: Built, awaiting human review

Goal: Secrets, identities and signed software in place before any payment code

Depends on: E

Build: Vault with auto-unseal; cert-manager with an internal certificate authority; SPIRE workload identities; Kyverno policies (signed images only, no privileged pods, limits required); Falco; default- deny network policies; Keycloak for staff with hardware keys

Tasks:

- [x] F.1 Argo CD apps for Vault, cert-manager, SPIRE, Kyverno, Falco
- [x] F.2 Kyverno policies: signed images, no privileged pods, limits required
- [x] F.3 Kyverno CLI tests in CI
- [x] F.4 Default-deny network policies
- [x] F.5 Keycloak realm for staff with hardware keys

Agent prompt:

```text
Read docs/design/techstack.md, Security stack. Add Argo CD applications for Vault, cert-manager, SPIRE, Kyverno and Falco under platform/security/. Write Kyverno policies and their tests with the kyverno CLI. Show a demo where an unsigned image is rejected. Do not generate or store any real keys.
```

Done when:

- [ ] An unsigned image is refused
- [x] a pod gets a database password from Vault that expires
- [x] a policy test suite runs in CI

Human review: Security lead

What was built and what changed from the plan:

- `platform/security/apps/*.yaml` (+ `values/`): Vault, cert-manager, SPIRE, Kyverno, Falco and
  Keycloak, picked up by the platform ApplicationSet from stage E.
- Kyverno policies: signed images (cosign keyless, this repo's build-sign workflow), digest from
  a FacePal registry, no privileged pods or host access, non-root, requests and limits, and a
  generated default-deny NetworkPolicy. `kyverno test`: 15 results as expected. The base Helm
  chart's output is also checked against the policies.
- Vault: `configure.sh` (dynamic DB credentials per service, Kubernetes auth roles, PKI
  intermediate, transit) and `test-dynamic-creds.sh`, which passes here: admin password rotated
  away, a 4 s service login works, then stops working.
- Keycloak realm `facepal-staff`: FIDO2 hardware keys with PIN, no passwords.
- "An unsigned image is refused": the policy refuses it, but in this build sandbox the Sigstore
  trust root is blocked, so the refusal reason was the network, not the signature. The CI step
  `scripts/policies.sh demo` only passes when the reason is the missing signature; still to be
  confirmed on the first CI run. Box left unticked until then.
- Decisions recorded in ADR-0011.
