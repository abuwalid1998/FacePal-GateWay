# Runbooks

One runbook per alert rule in
[platform/observability/rules/facepal-alerts.yaml](../observability/rules/facepal-alerts.yaml),
written from [_template.md](_template.md). `tests/runbooks/` checks that every alert links to its
runbook and every runbook to its alert. Severity `page` wakes on-call through Alertmanager;
`ticket` goes to the owning team's queue for working hours. Site-wide procedures are in
[docs/runbooks/](../../docs/runbooks/) (site failover, backup restore); the incident procedure is
[incident.md](../../docs/runbooks/incident.md).

| Alert | Severity | Owner |
|-------|----------|-------|
| [FacePalErrorBudgetBurnFast](error-budget-burn-fast.md) | page | platform-lead |
| [FacePalErrorBudgetBurnSlow](error-budget-burn-slow.md) | ticket | platform-lead |
| [FacePalDeploymentUnavailable](deployment-unavailable.md) | page | platform-lead |
| [FacePalPaymentLatencyHigh](payment-latency-high.md) | page | platform-lead |
| [FacePalRiskDecisionSlow](risk-decision-slow.md) | page | ml-lead |
| [FacePalRiskModelUnavailable](risk-model-unavailable.md) | ticket | ml-lead |
| [FacePalUnknownStatusStuck](unknown-status-stuck.md) | page | head-of-payments-operations |
| [FacePalHoldQueueGrowing](hold-queue-growing.md) | ticket | fraud-lead |
| [FacePalApprovalRejectionsHigh](approval-rejections-high.md) | ticket | security-lead |
| [FacePalConnectorDown](connector-down.md) | page | head-of-payments-operations |
| [FacePalIburaqDown](iburaq-down.md) | page | head-of-payments-operations |
| [FacePalIntegrationDegraded](integration-degraded.md) | ticket | head-of-payments-operations |
| [FacePalReconciliationRunFailed](reconciliation-run-failed.md) | ticket | finance-lead |
| [FacePalReconciliationBreaksSpike](reconciliation-breaks-spike.md) | ticket | finance-lead |
| [FacePalCertificateExpiringSoon](certificate-expiring-soon.md) | ticket | security-lead |
| [FacePalCellCapacityHigh](cell-capacity-high.md) | ticket | platform-lead |
| [FacePalDatabaseNodeDown](database-node-down.md) | page | platform-lead |
| [FacePalKafkaBrokerDown](kafka-broker-down.md) | page | platform-lead |
| [FacePalVaultQuorumAtRisk](vault-quorum-at-risk.md) | page | security-lead |
| [FacePalWorkloadIdentityDown](workload-identity-down.md) | page | security-lead |
| [FacePalVolumeFilling](volume-filling.md) | ticket | platform-lead |
