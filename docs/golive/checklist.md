# Go-live checklist (stage Y.4)

Every item is ticked by its owner, with a link to the evidence, never by an agent. The founder
calls go or no-go when every item is ticked or has a written, signed exception. Owners are roles
(the same names as the approval pack); the pilot bank's items are signed by its change board.

## Approvals (stage X)

- [ ] Written PMA approval received and filed with [PMA-01](../approvals/pma-pack/PMA-01-prior-written-approval.md). Owner: founder
- [ ] Every gap in the [PMA pack](../approvals/pma-pack/README.md) closed or accepted in writing by the PMA. Owner: legal-counsel
- [ ] Penetration test and retest with no open critical or high finding ([scope](../approvals/pentest/scope.md)). Owner: security-lead
- [ ] Liveness lab report against ISO/IEC 30107-3 ([plan](../approvals/liveness-lab/test-plan.md)). Owner: ml-lead
- [ ] The pilot bank signed its iBURAQ test results ([plan](../approvals/iburaq/test-plan.md)). Owner: head-of-payments-operations
- [ ] Cards in or out of the pilot decided and recorded as an ADR ([scoping](../approvals/pci-dss/scope.md)). Owner: founder
- [ ] The bank's security and change approvals for the connector and the SDK in its app. Owner: pilot-bank

## Sites and infrastructure

- [ ] Site A hardware racked and its modules and settings written ([site-a](../../infra/live/production/site-a/README.md)). Owner: platform-lead
- [ ] On the first cluster: add-ons land on the untainted `system` nodes, a pod without a policy cannot reach another namespace, and a volume can be claimed ([ADR-0082](../adr/0082-shared-node-groups-network-policy-and-volumes.md)). Owner: platform-lead
- [ ] Production Site B and Site A applied by a person from `infra/live/production/` (`make site ENV=production`, plan read first). Owner: platform-lead
- [ ] Private links to the pilot bank and between the sites up and tested. Owner: platform-lead
- [ ] Every production image built, scanned and signed by build-sign.yml, including `ml/risk`; Kyverno refuses unsigned images in every zone, `ml` included. Owner: platform-lead
- [ ] The staging load run and the chaos experiments passed on a cluster ([W report](../evidence/W-report.md)). Owner: platform-lead
- [ ] Site failover and backup restore drilled at production scale ([site-failover](../runbooks/site-failover.md), [backup-restore](../runbooks/backup-restore.md)). Owner: platform-lead

## Keys and secrets

- [ ] HSM key ceremonies at both sites, with witnesses ([key-ceremony.md](key-ceremony.md)). Owner: security-lead
- [ ] Databases and their roles made (`platform/data/databases.sh`) before Vault's `configure.sh`, and a snapshot schedule started for each (`docs/runbooks/backup-restore.md`). Owner: platform-lead
- [ ] Vault initialised at each site; the encrypted recovery shares held by the two key officers. Owner: security-lead
- [ ] Platform secrets (Grafana sign-in, Alertmanager receivers) stored in Vault and present in the cluster ([platform-secrets.md](platform-secrets.md)); no secret in Git. Owner: security-lead
- [ ] The bank's app IDs and signing certificates registered in its tenant file (`apps`, ADR-0020). Owner: head-of-payments-operations
- [ ] The bank's dashboard actor keys in its tenant file (`dashboard.actor_keys`, ADR-0031). Owner: head-of-payments-operations

## Data

- [ ] Evidence and reconciliation retention confirmed against the PMA's rule and set in `infra/live/production/site-b/storage`. Owner: legal-counsel
- [ ] Logs kept 90 days (Loki) and verified on the cluster ([PMA-13](../approvals/pma-pack/PMA-13-log-retention.md)). Owner: platform-lead
- [ ] The face models chosen, licensed and signed (milestone 2). Owner: ml-lead
- [ ] The production merchants' records loaded through merchant onboarding; the sandbox seed file is not used. Owner: head-of-payments-operations

## Operations

- [ ] On-call tool chosen and its webhook URLs stored in Vault for Alertmanager (`on-call`, `tickets`, `watchdog`). Owner: platform-lead
- [ ] On-call rota staffed, two people per week, with phone numbers in the tool, not in Git. Owner: platform-lead
- [ ] A test page reaches the on-call phone and the Watchdog alert is green. Owner: platform-lead
- [ ] Every runbook read by the on-call team ([runbooks](../../platform/runbooks/README.md)). Owner: platform-lead
- [ ] Game day run and its actions closed ([game-day.md](game-day.md)). Owner: platform-lead
- [ ] Incident contacts at the bank, iBURAQ and the PMA written into the incident record template ([incident](../runbooks/incident.md)). Owner: head-of-payments-operations
- [ ] The PMA incident notification deadline and channel confirmed (PMA-12). Owner: legal-counsel
- [ ] Status notices rehearsed: a test notice posted and removed for the pilot bank ([notices](../../platform/status/notices.yaml)). Owner: head-of-payments-operations
- [ ] Rollback rehearsed: a release rolled back and the kill switch turned off and on in staging ([rollback](../runbooks/rollback.md)). Owner: platform-lead

## Go live

- [ ] Production smoke payment between staff accounts at the pilot bank ([smoke-payment.md](smoke-payment.md)). Owner: head-of-payments-operations
- [ ] The SDK rolled out to staff only (`sdk.rollout_percent` for staff cohort, stage Z). Owner: product-owner
- [ ] Go decision recorded with the date, the people present and every exception. Owner: founder
