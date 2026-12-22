# Runbook: FacePalVaultQuorumAtRisk

| | |
|---|---|
| Alert | `FacePalVaultQuorumAtRisk` |
| Severity | page |
| Owner | security-lead |
| Rule | [facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml) |

Fewer than three Vault nodes have been ready for 5 minutes.

## What it means

A node is lost, sealed (it cannot reach the HSM) or out of the Raft group. Two nodes still serve. With one, Vault stops: services keep their database logins until those expire (one hour), and nothing encrypted through Vault can be read.

## Who is affected

Nobody while two nodes are ready. Below that, new payments fail as soon as a service needs an account reference.

## Check first

1. `kubectl -n vault get pods -o wide`: a running pod that is not ready is usually sealed.
2. `kubectl -n vault exec vault-0 -- vault status` on each pod: sealed or not, and the leader. It prints no secret.
3. The HSM: its own console, and the link to it, when a pod says the seal is unavailable.

## Fix

1. A lost node: let the cluster start a new pod; it unseals through the HSM and joins by itself.
2. A sealed node: restore the HSM or its link; the node unseals by itself. Never change the seal settings to get around it.
3. Recovery shares do not unseal Vault. They are used only with both key officers present, for the operations in the [key ceremony](../../docs/golive/key-ceremony.md).

## Escalate

Call the security lead at once when only one node is ready, and open an incident. Call the HSM vendor when the HSM does not answer.

## Afterwards

Record the cause. Check that the audit log has no gap for the time the node was away.
