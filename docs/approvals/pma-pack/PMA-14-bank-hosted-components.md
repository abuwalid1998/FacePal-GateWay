# PMA-14: Components hosted by a bank follow the bank's own rules

Source: PMA Instructions No. 6 of 2022, as summarised in [techstack.md](../../../docs/design/techstack.md); confirm against the instruction text
Owner: solution-architect
Status: Partly met

## Requirement

When a bank hosts a FacePal part, such as the bank connector, the bank applies PMA Instructions
No. 6 of 2022 and its own approvals.

## How FacePal meets it

The connector is a signed release the bank installs in its own network, with an installer, a
verification step and its own TLS keys; it calls out to FacePal and needs no inbound opening.

## Evidence

- [connector/README.md](../../../connector/README.md): the bank connector
- [docs/adr/0019-bank-connector.md](../../../docs/adr/0019-bank-connector.md): its design
- [docs/stages/O.md](../../../docs/stages/O.md): the package the bank's architects review

## Gaps

- TODO(head-of-payments-operations): obtain the pilot bank's security and change approvals for
  the connector.
