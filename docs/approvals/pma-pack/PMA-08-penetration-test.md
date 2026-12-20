# PMA-08: Penetration tests at least yearly

Source: PMA Instructions No. 3 of 2022, as summarised in [techstack.md](../../../docs/design/techstack.md) ("What the PMA rules require"); confirm against the instruction text
Owner: security-lead
Status: Partly met

## Requirement

An independent penetration test runs at least once a year and its results are filed with the
PMA.

## How FacePal meets it

Stage W ran FacePal's own ASVS level 3 checks against every local service and fixed what they
found; the open findings have owners and none is high or critical. The independent test is
scoped in the pen-test plan.

## Evidence

- [docs/security/findings.md](../../../docs/security/findings.md): the findings register
- [docs/evidence/W/security-local](../../../docs/evidence/W/security-local): the stack security checks
- [docs/approvals/pentest/scope.md](../../../docs/approvals/pentest/scope.md): scope and rules of engagement for the independent test

## Gaps

- TODO(security-lead): commission the independent penetration test against staging and attach
  its report with no open critical or high findings.
