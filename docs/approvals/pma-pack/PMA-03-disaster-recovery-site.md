# PMA-03: A tested disaster recovery site

Source: PMA Instructions No. 3 of 2022, as summarised in [techstack.md](../../../docs/design/techstack.md) ("What the PMA rules require"); confirm against the instruction text
Owner: platform-lead
Status: Partly met

## Requirement

A disaster recovery site exists and its failover has been tested.

## How FacePal meets it

Both sites are active and serve traffic, so the second site is not cold standby. The site-
failover and backup-restore runbooks were rehearsed in stage W on the local stack (a database
node killed under load, a backup restored and checked).

## Evidence

- [docs/runbooks/site-failover.md](../../../docs/runbooks/site-failover.md): how a site is taken out and traffic moves
- [docs/runbooks/backup-restore.md](../../../docs/runbooks/backup-restore.md): restoring from the third location
- [docs/evidence/W/db-drills-local](../../../docs/evidence/W/db-drills-local): the local failover, restore and latency drills

## Gaps

- TODO(platform-lead): run the site failover between Site A and Site B in staging and production
  (stage Y game day) and link the record here.
