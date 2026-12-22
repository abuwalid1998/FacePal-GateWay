# Runbook: FacePalKafkaBrokerDown

| | |
|---|---|
| Alert | `FacePalKafkaBrokerDown` |
| Severity | page |
| Owner | platform-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

A Kafka broker, controller or Connect worker has not been ready for 5 minutes.

## What it means

With one broker of three down, topics keep two copies and go on. With two down, writes stop. A Connect worker that is down stops the outbox: events wait in each service's database and are sent when it is back. No event is lost.

## Who is affected

Money keeps moving. Merchants get webhooks late, the dashboard's live monitor stands still, and the risk engine's history and the reports fall behind.

## Check first

1. `kubectl -n <namespace> get pods -o wide` and `kubectl -n <namespace> get kafka,kafkaconnect,kafkaconnector` for the state the operator reports.
2. The Strimzi operator's log for a rolling restart it is doing itself; that ends without help.
3. FacePalVolumeFilling for the broker's volume.
4. A failed connector: `kubectl -n <namespace> describe kafkaconnector <name>` shows its error.

## Fix

1. Let the operator restart or reschedule the pod; never delete a broker's volume.
2. A connector that failed: fix the cause, then set the annotation `strimzi.io/restart=true` on it and write it into the incident record.
3. Check afterwards that the consumers catch up: the live monitor moves and webhooks go out.

## Escalate

Call the platform lead when two brokers are down, or when webhooks are more than 15 minutes late: then tell the merchants' support as well.

## Afterwards

Record the delay merchants saw. If a disk filled, review the topics' retention.
