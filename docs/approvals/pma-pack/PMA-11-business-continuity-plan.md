# PMA-11: Business continuity plan

Source: PMA Instructions No. 3 of 2022, as summarised in [techstack.md](../../../docs/design/techstack.md) ("What the PMA rules require"); confirm against the instruction text
Owner: founder
Status: Partly met

## Requirement

FacePal has a business continuity plan covering the loss of a site, a provider or key people.

## How FacePal meets it

Technical continuity is designed and rehearsed locally (two active sites, backups at a third
location, failover and restore runbooks). The organisational plan (people, suppliers,
communication with banks and the PMA) is not written yet.

## Evidence

- [docs/runbooks/site-failover.md](../../../docs/runbooks/site-failover.md): losing a site
- [docs/runbooks/backup-restore.md](../../../docs/runbooks/backup-restore.md): restoring data
- [docs/evidence/W-report.md](../../../docs/evidence/W-report.md): recovery measured against the targets

## Gaps

- TODO(founder): write the organisational business continuity plan (roles, deputies, suppliers,
  bank and PMA communication) and have it approved.
