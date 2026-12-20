# Runbook: FacePalCellCapacityHigh

| | |
|---|---|
| Alert | `FacePalCellCapacityHigh` |
| Severity | ticket |
| Owner | platform-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

Payments started in a cell have been above 60% of the cell's tested peak for 30 minutes.

## What it means

The cell is filling up. The tested peak is in the recording rule `facepal:cell_tested_peak_payments_per_second` (the design target until the staging load run measures it).

## Who is affected

Nobody yet. Past the tested peak, latency and errors rise for every bank in the cell.

## Check first

1. Grafana: payments started per cell and the trend over the last weeks.
2. Is it a one-off (a holiday, a promotion) or steady growth?
3. Are latency and error alerts quiet in the cell?

## Fix

1. Steady growth: add a cell (`make cell CELL=<name>` from [cell.yaml.tmpl](../cells/cell.yaml.tmpl); steps in [docs/pilot](../../docs/pilot/README.md#a-new-cell-z4)) and put the next bank there.
2. A one-off: scale the cell's deployments within its node group and watch.

## Escalate

Raise it with the platform lead; a new cell takes about a day.

## Afterwards

TODO(platform-lead): replace the tested peak in the rule with the staging load run's measured number once it runs.
