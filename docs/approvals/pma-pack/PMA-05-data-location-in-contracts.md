# PMA-05: Provider contracts name where data is stored

Source: PMA Instructions No. 3 of 2022, as summarised in [techstack.md](../../../docs/design/techstack.md) ("What the PMA rules require"); confirm against the instruction text
Owner: legal-counsel
Status: Gap

## Requirement

The contract with each hosting provider names where data is stored.

## How FacePal meets it

Payment data is held at Site A and Site B only; face data never leaves the phone. Buckets,
databases and backups are declared per site in infrastructure code, so the locations in the
contracts can be checked against the code.

## Evidence

- [infra/modules/storage/main.tf](../../../infra/modules/storage/main.tf): buckets declared per site
- [docs/design/solution-design.md](../../../docs/design/solution-design.md): where each component runs

## Gaps

- TODO(legal-counsel): attach the signed provider contracts (co-location, cloud, backup
  location) with the data-location clauses.
