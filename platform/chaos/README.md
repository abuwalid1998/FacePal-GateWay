# Chaos experiments (stage W, W.2, ADR-0051)

The four failures stage W must survive, as LitmusChaos `ChaosEngine`s in `experiments/`:

| Failure | Experiment | Holds if |
|---------|-----------|----------|
| Pod | `pod-loss.yaml`: a third of cell-01's FacePal pods force-deleted every 30 s for 10 minutes | approvals ≥ 99.9% and p95 < 300 ms throughout, no payment unknown for more than 60 s, none left unknown |
| Node | `node-loss.yaml`: one of cell-01's nodes drained for 10 minutes | as for pod loss |
| Cell | `cell-loss.yaml`: every cell-01 pod cut off the network for 5 minutes | cell-02's approvals ≥ 99.9% throughout; none of cell-01's payments left unknown after |
| Site | `site-loss.yaml`: every FacePal pod at Site B cut off for 10 minutes | Site A's approvals ≥ 99.9% within 5 minutes (RTO); none left unknown after |

The probes read Prometheus: the payment request service's approval metrics and the engine's
`facepal_payments_in_state` and `facepal_payments_oldest_unknown_seconds` (aggregated with
`max`, since every replica reports the same database counts). After each run, the ledger check
(`tests/load/ledger`) proves no payment was lost or doubled.

## Where it runs

- Argo CD installs Litmus (`litmus-core` 3.31.1, `kubernetes-chaos` 3.33.0) and the `litmus-admin`
  account (`rbac/`) through `platform/bootstrap/applicationsets/chaos.yaml`, only on clusters
  registered with `CHAOS=allowed make gitops`, which is refused for production. It never syncs a
  `ChaosEngine`, so no sync or self-heal can start a failure.
- `platform/chaos/run.sh pod|node|cell|site` applies one experiment on the current context, waits
  for its verdict and keeps it in `docs/evidence/W/chaos-staging-<failure>/`. Start the load
  first and run the ledger check after (`tests/load/README.md`).
- `go test ./platform/chaos` checks the manifests without a cluster: one experiment per failure,
  the probes each must have, the metrics they read exist, and the ApplicationSet's limits.

## Locally

`tests/load/run-chaos.sh` is the same drill on one machine: under load it kills and restarts the
engine, payment requests, the risk engine, Redis, a bank connector, PostgreSQL and the FPID vault,
and makes every 10th payer's payment go UNKNOWN at iBURAQ. Results: `docs/evidence/W/chaos-local/`.
