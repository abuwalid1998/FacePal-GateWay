# Rollback plan (stage Y)

Owner: platform-lead. Every rollback below is a Git change that Argo CD applies, except the
emergency kill switch, which is also a Git change but is made first and reviewed after. Nothing
here touches production credentials or keys; nobody edits a production database by hand.

Choose the smallest rollback that stops the harm, in this order.

## 1. A service release

1. In Argo CD, find the application (service and cell) and the last revision that was healthy.
2. Revert the release commit in Git (`git revert`), push, and let Argo CD sync. Use Argo CD's
   own rollback only in an emergency, and then revert in Git within the hour so the next sync
   does not bring the bad release back.
3. Database migrations are additive (Flyway, one version forward): a rollback never runs a down
   migration. The previous release must still work on the new schema; the change process checks
   this before a release with a migration goes out (go-live checklist).
4. Watch `FacePalErrorBudgetBurnFast` and the service's dashboard for 15 minutes.

## 2. A risk model or threshold

1. Set the canary share to 0 in [models.yaml](../../platform/risk-models/models.yaml), or point
   `live` back to the previous model version; the risk engine follows within a minute
   (ADR-0054).
2. A threshold or rule change in a bank's tenant file or the Fraud centre: revert it through
   the same maker-checker change that made it.

## 3. The phone SDK for one bank

1. Lower `sdk.rollout_percent` in the bank's tenant file (`tenants/<bank>.yaml`) to the last
   cohort that was healthy, or to 0. The signed SDK settings carry it to phones (ADR-0020).
2. Raise `sdk.min_version` only to block a release that is harmful, never to force upgrades in
   an incident.

## 4. The kill switch: FacePal off for one bank

1. Set `sdk.enabled: false` in the bank's tenant file. Every app falls back at once to the
   bank's own confirmation (`sdk.fallback`); in-store terminals show the fallback.
2. Payments already sent finish normally; inquiries and reconciliation continue. Nothing is
   cancelled by switching off.
3. Tell the bank (the head of payments operations) and post a status notice
   ([platform/status/notices.yaml](../../platform/status/notices.yaml)).
4. Switching back on is a new change, approved by the bank and the platform lead.

## 5. Infrastructure

Revert the Terraform change in Git and run the plan; a human with production access reviews and
applies it (the production apply is never run by an agent). A site that is lost is not rolled
back: follow [site-failover.md](site-failover.md).

## Order for the approval evidence release (ADR-0076)

Deploy the trust engine, then the transaction engine, then payment-request. Roll back in the opposite
order: an older transaction engine refuses a payment that carries `approval`.

## After any rollback

Record it in the incident or change record: what was rolled back, when, by whom, and the
evidence that it stopped the harm. The fix goes forward with a test that would have caught it.
