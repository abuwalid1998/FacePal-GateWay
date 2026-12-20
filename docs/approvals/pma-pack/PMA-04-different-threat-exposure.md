# PMA-04: Primary and recovery sites differ in their exposure to the same threats

Source: PMA Instructions No. 3 of 2022, as summarised in [techstack.md](../../../docs/design/techstack.md) ("What the PMA rules require"); confirm against the instruction text
Owner: solution-architect
Status: Partly met

## Requirement

The primary and the disaster recovery sites must not share exposure to the same threats.

## How FacePal meets it

Site A is a PMA-approved co-location data centre in Palestine, Site B a cloud region in Europe,
outside the Gulf; a third location holds encrypted backups and the database's tie-breaking
replica. The 2026 strikes on Gulf data centres are the reason one region, or two in one area, is
not enough.

## Evidence

- [docs/design/techstack.md](../../../docs/design/techstack.md): infrastructure overview and hosting options
- [docs/adr/0010-site-b-on-aws.md](../../../docs/adr/0010-site-b-on-aws.md): Site B

## Gaps

- TODO(solution-architect): name the co-location provider and Site B's region in the hosting
  plan once contracted; Site A is not yet in infra/live (stage Y).
