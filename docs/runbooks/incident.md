# Incident procedure (stage Y)

Owner: head-of-payments-operations, with the platform lead for technical command. An incident is
anything that stops or corrupts payments for customers, merchants or a bank, any security event,
and any suspected loss or exposure of data. When in doubt, open one; closing a small incident
costs less than missing a big one.

## Severity

| Severity | Examples | Response |
|----------|----------|----------|
| SEV1 | Payments failing for a bank or a cell; a site lost; suspected data exposure; an attack in progress | On-call pages the incident commander now; bank told within 15 minutes |
| SEV2 | Payments degraded (slow, some failing); one link down with a fallback working; risk decisions without the model for over an hour | Incident commander within 30 minutes; bank told within an hour |
| SEV3 | One merchant or a few payments affected; a ticket alert that will not clear | Owning team in working hours |

## Roles

- **Incident commander** (on-call lead): owns the incident, decides, keeps the timeline.
- **Technical lead**: the owner role named in the alert's runbook; fixes.
- **Communications**: head of payments operations; talks to the bank, posts the status notice (platform/status/notices.yaml).
- **Security lead**: joins every security event and every suspected data exposure.

## Steps

1. Open the incident record with the time, the alert or report that started it, and a severity.
2. Follow the alert's runbook ([platform/runbooks/](../../platform/runbooks/README.md)). Stop the
   harm first with the smallest rollback ([rollback.md](rollback.md)); find the cause after.
3. Post a status notice for the affected banks: a reviewed commit to
   [platform/status/notices.yaml](../../platform/status/notices.yaml) (state, start, banks; codes
   only), then `scripts/config-maps.py`; it shows on each bank's Integrations page once Argo CD
   syncs. Call the bank's desk as well; the notice does not replace the call. Remove or end the
   notice when resolved.
4. Keep evidence: trace IDs, alert times, Argo CD revisions. Never copy tokens, signatures,
   account references or customer data into the record or a chat.
5. Resolve when the alert clears and payments flow; check UNKNOWN payments drained and the next
   reconciliation run.

## Telling the regulator and the bank

- The pilot bank: as in the severity table, through its incident desk; its own obligations follow
  its contract with FacePal.
- The PMA: FacePal must notify incidents to the PMA within a deadline and through a channel set
  by its instructions. TODO(legal-counsel): confirm the deadline, the channel and which
  severities count (PMA-12 in the approval pack); until then, every SEV1 and every security
  event is reported to legal counsel the same day, who decides.
- Customers whose data may be affected: legal counsel decides with the bank.

## After the incident

A written review within five working days for SEV1 and SEV2: timeline, impact (payments,
minutes, banks), cause, what went well, actions with owners. Actions that prevent a repeat come
first; each gets a test or an alert.
