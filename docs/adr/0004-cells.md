# ADR-0004: Cell-based architecture, one bank tenant per cell

- Status: accepted
- Date: 2026-12-09
- Deciders: solution architect, platform lead
- Stage: A

## Context
FacePal must reach 2,000 payments per second at launch, grow without making one database
bigger, and keep a fault inside one slice (docs/design/techstack.md, "How it scales").

## Decision
The backend is split into identical cells, each with its own services, database, cache and
event log, sized for a tested peak of 1,000 payments per second and planned load of 500. A
tenant file in `tenants/` maps each bank to a cell (or several cells by account range). The cell
router at the edge reads these files. Shared services (dashboard, reporting, ML training) read
from Kafka and the lakehouse, never from a cell's database. A new cell is added when one passes
60% of its tested peak for a week.

## Consequences
- No query may join data across cells; every table carries the tenant ID.
- Tenant moves between cells are a planned migration, not a configuration flip.
- Locally there is one cell (`cell-01`).
