# PMA approval pack (stage X.1)

The evidence index for FacePal's application to the Palestine Monetary Authority. One file per
requirement; each says where the requirement comes from, who owns it, what in the repository
meets it and what is still missing, as an open item naming its owner role. Requirements are taken from the summary in
[techstack.md](../../design/techstack.md); legal counsel confirms them against the instruction texts.

Nothing here claims an outside result. The PMA's approval, the provider contracts, the Cloud
Controls Matrix report, the penetration test and the liveness lab report are attached when they
exist. `make test-evidence` checks that every link resolves and every gap names an owner
(`tests/approvals/test_pma_pack.py`).

| Requirement | Title | Status | Owner |
|-------------|-------|--------|-------|
| [PMA-01](PMA-01-prior-written-approval.md) | Prior written approval to use cloud for critical systems | Gap | founder |
| [PMA-02](PMA-02-availability.md) | Critical systems available at least 99.9% | Partly met | platform-lead |
| [PMA-03](PMA-03-disaster-recovery-site.md) | A tested disaster recovery site | Partly met | platform-lead |
| [PMA-04](PMA-04-different-threat-exposure.md) | Primary and recovery sites differ in their exposure to the same threats | Partly met | solution-architect |
| [PMA-05](PMA-05-data-location-in-contracts.md) | Provider contracts name where data is stored | Gap | legal-counsel |
| [PMA-06](PMA-06-legal-opinion-for-providers-abroad.md) | Legal opinion when a provider is abroad | Gap | legal-counsel |
| [PMA-07](PMA-07-cloud-controls-matrix-report.md) | Compliance report against the Cloud Controls Matrix | Gap | security-lead |
| [PMA-08](PMA-08-penetration-test.md) | Penetration tests at least yearly | Partly met | security-lead |
| [PMA-09](PMA-09-hosting-plan.md) | Hosting plan | Partly met | platform-lead |
| [PMA-10](PMA-10-data-flows.md) | Data flows | Met in the repository | solution-architect |
| [PMA-11](PMA-11-business-continuity-plan.md) | Business continuity plan | Partly met | founder |
| [PMA-12](PMA-12-incident-notification.md) | Cyber incidents notified to the PMA | Gap | security-lead |
| [PMA-13](PMA-13-log-retention.md) | Audit logs kept as the PMA requires | Partly met | security-lead |
| [PMA-14](PMA-14-bank-hosted-components.md) | Components hosted by a bank follow the bank's own rules | Partly met | solution-architect |
| [PMA-15](PMA-15-vulnerability-scans.md) | Regular vulnerability scans | Partly met | security-lead |
| [PMA-16](PMA-16-liveness-lab-test.md) | Liveness lab test of the FaceReader | Partly met | ml-lead |
