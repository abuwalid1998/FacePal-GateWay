# PMA-10: Data flows

Source: PMA Instructions No. 3 of 2022, as summarised in [techstack.md](../../../docs/design/techstack.md) ("What the PMA rules require"); confirm against the instruction text
Owner: solution-architect
Status: Met in the repository

## Requirement

The application shows what data flows between which systems and where it is stored.

## How FacePal meets it

Every component, the data it holds and the calls between them are in the solution design; the
threat model draws the trust boundaries. Face images and templates stay on the phone: no server
API has a field for them, which a contract test enforces, and card numbers never reach FacePal
(token references only).

## Evidence

- [docs/design/solution-design.md](../../../docs/design/solution-design.md): components, data and calls
- [docs/security/threat-model.md](../../../docs/security/threat-model.md): trust boundaries and data flows
- [contracts/contracts_test.go](../../../contracts/contracts_test.go): no face or card-number fields in any contract (TestNoFaceOrCardFieldsAnywhere)
- [contracts/callers.yaml](../../../contracts/callers.yaml): which workload may call which path

## Gaps

- None.
