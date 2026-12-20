# PCI DSS scoping (stage X.4)

Decision: open. Account-to-account payments through iBURAQ are the pilot default, and the plan
lets the card path (stage T) follow the pilot. TODO(founder): decide whether cards are in the
pilot, with the pilot bank and the acquirer; record the decision as an ADR.

## If cards are not in the pilot

The card path stays off in the pilot tenants (no card link, no card rail), and the PCI DSS
assessment moves to before cards go live.

## If cards are in the pilot

What is in the cardholder data environment, and the evidence that keeps it small:

- `services/token-service` alone runs in the `pci` namespace and node group (ADR-0025); it is the
  only place a token's digits exist, and card numbers never reach FacePal: the schemes' token
  services hold them.
- Ingress to `pci` only from the cells' FPID vault and transaction engine over mutual TLS
  (`contracts/callers.yaml`); default-deny network policy, signed images by digest.
- The DLP scan in `make e2e` finds no card numbers in any database or log.

TODO(security-lead): choose the QSA, run the assessment (SAQ or report on compliance as the
acquirer requires) and attach it.
