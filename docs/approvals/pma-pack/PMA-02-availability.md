# PMA-02: Critical systems available at least 99.9%

Source: PMA Instructions No. 3 of 2022, as summarised in [techstack.md](../../../docs/design/techstack.md) ("What the PMA rules require"); confirm against the instruction text
Owner: platform-lead
Status: Partly met

## Requirement

Critical systems are available at least 99.9% of the time.

## How FacePal meets it

The design objective is 99.99% monthly, stricter than the minimum: two active sites, cells, a
replicated database across three locations, and every service stateless behind the edge. Stage W
measured the local stack under load and failure; staging and production measurements are still
to come.

## Evidence

- [docs/design/techstack.md](../../../docs/design/techstack.md): service level objectives (99.99% backend availability)
- [docs/evidence/W-report.md](../../../docs/evidence/W-report.md): load, chaos and database drills against the targets, local column
- [docs/adr/0004-cells.md](../../../docs/adr/0004-cells.md): cells limit the blast radius

## Gaps

- TODO(platform-lead): fill the staging column of the W report, then report production
  availability for the observation period of stage Z.
