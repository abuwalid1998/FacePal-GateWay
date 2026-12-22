# Runbook: FacePalVolumeFilling

| | |
|---|---|
| Alert | `FacePalVolumeFilling` |
| Severity | ticket |
| Owner | platform-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

A volume of the database, Kafka, Vault, SPIRE or the metrics store has had under 20% left for 15 minutes.

## What it means

Data grew faster than planned, or old data is not being removed: retention is too long, a snapshot schedule keeps too much, or a stopped consumer holds the outbox's change log.

## Who is affected

Nobody yet. A full volume stops the node that writes to it, and FacePalDatabaseNodeDown or FacePalKafkaBrokerDown follows.

## Check first

1. How fast it fills: `kubelet_volume_stats_available_bytes` for the claim over the last 7 days, and when it reaches zero.
2. For the database: whether a Kafka Connect connector is stopped (its change log grows until it is back).
3. For Kafka: which topic grew.

## Fix

1. Raise the volume's size in Git; the storage class lets a volume grow while it is in use.
2. If a connector is stopped, start it first: see [kafka-broker-down.md](kafka-broker-down.md).
3. Never delete files on the volume by hand.

## Escalate

Treat it as a page when under 5% is left or it will fill within a day.

## Afterwards

Move the size planned for the next cell to what was really used.
