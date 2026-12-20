# PMA-07: Compliance report against the Cloud Controls Matrix

Source: PMA Instructions No. 3 of 2022, as summarised in [techstack.md](../../../docs/design/techstack.md) ("What the PMA rules require"); confirm against the instruction text
Owner: security-lead
Status: Gap

## Requirement

A specialised firm reports FacePal's compliance against the Cloud Controls Matrix, or an
equivalent the PMA approves.

## How FacePal meets it

The repository holds the controls such a firm will assess: the ASVS level 3 and MASVS registers
with the test behind each verdict, the threat model, the admission and network policies, and
workload identity between all services.

## Evidence

- [docs/security/asvs.yaml](../../../docs/security/asvs.yaml): ASVS level 3 verdicts and the tests behind them
- [docs/security/masvs.yaml](../../../docs/security/masvs.yaml): MASVS verdicts
- [docs/security/threat-model.md](../../../docs/security/threat-model.md): threats and controls
- [platform/security/kyverno/policies](../../../platform/security/kyverno/policies): admission policies
- [docs/adr/0052-workload-identity-between-services.md](../../../docs/adr/0052-workload-identity-between-services.md): mutual TLS between services

## Gaps

- TODO(security-lead): engage the specialised firm and attach its CCM report; map its findings
  into docs/security/findings.md.
