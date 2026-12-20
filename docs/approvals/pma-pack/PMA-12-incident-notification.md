# PMA-12: Cyber incidents notified to the PMA

Source: [techstack.md](../../../docs/design/techstack.md), security controls ("Testing" and "Monitoring and response"); confirm against the instruction text
Owner: security-lead
Status: Gap

## Requirement

Cyber events are reported to the PMA as its rules require.

## How FacePal meets it

Audit logs, Falco and the WAF feed the SIEM; alerts page on-call through runbooks (stage Y). The
notification step to the PMA, with its deadline and contact, belongs in the incident runbook.

## Evidence

- [docs/design/techstack.md](../../../docs/design/techstack.md): monitoring and response controls

## Gaps

- TODO(security-lead): confirm the PMA's notification deadline and channel and add them to the
  incident runbook of stage Y.
