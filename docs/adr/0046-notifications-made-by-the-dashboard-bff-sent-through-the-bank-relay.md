# ADR-0046: The dashboard BFF makes notifications and sends them through the bank's relay

Status: Accepted (stage U part 5f)
Deciders: head of operations (who is told and escalation), head of risk (fraud alerts), security
lead (what a message may carry, the relay), the bank's IT (email, SMS and chat)
Related: ADR-0026 (BFF, policy, maker-checker), ADR-0029 (integration status), ADR-0030 (reports),
ADR-0031 (audit log, SIEM over TLS), ADR-0041 (fraud alerts and their escalation in the risk
engine), ADR-0045 (maintenance windows), BRD "Notification centre (NT)" and "Business rules and
service levels"

## Context
The Notification centre is the twelfth module, open to every role: "alerts and approvals addressed
to the user". The BRD asks for:

- NT-01 (Must): in-app notifications for alerts, approvals and report completions, addressed to the
  user or their role, appearing within 5 seconds;
- NT-02 (Should): delivery by email, SMS or the bank's chat tool per alert type and severity,
  configurable per role; a critical alert reaches the on-call role by SMS within 60 seconds;
- NT-03 (Must): escalation when an alert is not acknowledged within its service level, following
  the service-level table (acknowledge within, resolve within, escalate to);
- IN-08: no alert inside a declared maintenance window.

Part of this exists. The risk engine already gives each fraud alert `ack_due_at` and escalates an
unacknowledged one to FRM and then to the head of risk (`escalated_to`, ADR-0041). The BFF already
knows every approval (its `actions` table), every report run (`report_runs`), the integration
status (ADR-0029) and the maintenance windows (ADR-0045), and each of those writes an entry to its
audit log. `services/notifications` (stage N) serves merchants' webhooks and customers' phones; it
knows nothing of bank staff, and staff identities stay in the bank's realm and the BFF.

## Options considered
1. Where notifications are made: (a) in the BFF, from its own audit log (approvals, report runs)
   and from gateway-v1 reads it already makes (fraud alerts, exceptions, integration status), with
   no contract change; (b) a staff notification service in the cell with a new gateway-v1 stream,
   which would need staff identities and roles in the cell.
2. Within 5 seconds (NT-01): (a) the BFF reads its audit log every second and the gateway every 2
   seconds, and the browser asks for a summary every 3 seconds; (b) a server-sent event stream per
   browser. (a) holds no connection per user, works behind every proxy the bank has, and fits the
   health strip, which already polls.
3. Addressing: (a) a notification is for one user (the maker of an action, the user who ran a
   report) or for a role family; a role's notification reaches everyone holding that role or a
   clone of it, and one person's acknowledgement acknowledges it for the role, as on-call works;
   (b) a copy per user, each acknowledged alone, which leaves nobody accountable for escalation.
4. Escalation (NT-03): (a) fraud alerts are escalated by the risk engine, as now, and the BFF only
   tells the party each escalation names; for the other rows of the table (EX-01, EX-04, EX-07,
   EX-08, a PMA service Down) the BFF escalates its own notification when nobody acknowledges it
   in the "acknowledge within" time, one step per window; (b) the BFF escalates fraud alerts too,
   which would escalate twice on two clocks.
5. Parties outside the dashboard (the head of risk, iBURAQ operations, finance, the CIO, the
   engineer on call): (a) contacts that exist only as routes to the bank's channels; (b) new
   dashboard roles, which the BRD's eleven roles do not have.
6. Email, SMS and chat (NT-02): (a) the BFF talks to a mail server, an SMS provider and a chat API,
   holding each one's secrets and every recipient's address; (b) the BFF posts each message to one
   HTTPS relay the bank runs (the BRD's dependency "Bank email, SMS or chat channel", owner Bank
   IT), naming a route reference the bank resolves to its own lists and on-call rotas.
7. Routes (NT-02 "configurable per role"): (a) per recipient (role or contact) and severity, the
   channels, the bank's reference and the language, changed as a whole table by an administrator
   with a second administrator approving, kept as versions like the bank settings; (b) per user
   preferences, which the BRD does not ask for and which would need staff addresses here.

## Decision
1(a), 2(a), 3(a), 4(a), 5(a), 6(b), 7(a).

What makes a notification, and for whom (severity in brackets):

| Source | Code | For | Acknowledge within, then escalate to |
|---|---|---|---|
| An action waits for a checker | `action.pending` | its checker roles (NORMAL) | - |
| An action is returned, rejected, expired, done or failed | `action.<status>` | its maker (NORMAL; FAILED HIGH) | - |
| A report run finishes | `report.ready` | the user who ran it (NORMAL) | - |
| A new fraud alert | `fraud_alert.new` | FRA (P1 CRITICAL, P2 HIGH, P3 NORMAL) | the risk engine escalates |
| A fraud alert escalated | `fraud_alert.escalated` | FRM, or the head of risk (CRITICAL) | - |
| EX-01 status unknown | `exception.raised` | OPS (CRITICAL) | 5 minutes: SUP, then iBURAQ operations |
| EX-04 debited, not credited | `exception.raised` | OPS (HIGH) | 15 minutes: SUP |
| EX-07 reconciliation break | `exception.raised` | OPS (HIGH) | 1 hour: SUP, then finance |
| EX-08 customer dispute | `exception.raised` | OPS (HIGH) | 4 hours: SUP and FRM |
| A PMA service Down, outside a window | `integration.down` | ENG and the engineer on call (CRITICAL) | 5 minutes: the CIO |

An escalation is a new notification (`<code>.escalated`, CRITICAL) for the next party, with the
same window again before the step after. Acknowledging any notification of a chain stops it. An
exception that leaves OPEN, or a service that is no longer Down, closes its notifications as
resolved, so nothing escalates after the work has started. Windows count clock time; the
"working hours" of EX-07 and EX-08 wait for the bank calendar (skipped.md, as for P2 alerts).

A notification holds a code, a severity, the object's ID (alert, exception, action, run or
service), a link to the page that shows it and the times; never an amount, a customer identifier
or free text a person wrote. Reading needs only `overview.view` (every role). Acknowledging is a
write with an Idempotency-Key, audited as `notification.acknowledged`.

New dashboard action, run by the BFF itself:

| Action | Permission | Makers | Checkers |
|---|---|---|---|
| `change_notification_routes` | `admin.users_roles` | ADM | ADM |

Routes are kept as versions (`notification_routes`), the whole table each time. A route names a
recipient (one of the eleven roles, or `HEAD_OF_RISK`, `IBURAQ_OPERATIONS`, `FINANCE`, `CIO`,
`ENG_ON_CALL`), a lowest severity, channels from EMAIL, SMS and CHAT, the bank's reference (a list
or rota name, never a person's address) and a language. With no route, notifications stay in-app.

Delivery: an outbox row per message; a job every 5 seconds posts it to the relay (`POST`, JSON:
message ID, channel, reference, severity, code, subject and text in the route's language, link),
at least once, with the message ID for the relay to drop duplicates. HTTPS with the bank's CA, as
the SIEM forwarding (ADR-0031); the relay accepts only the BFF's egress address. A message for a
service inside a maintenance window is not made at all (IN-08).

## Consequences
- No contract change; gateway-v1 and the cells are untouched. Two gateway reads every 2 seconds
  per bank (open fraud alerts, open exceptions) and the status read the BFF already makes.
- New tables `notifications`, `notification_deliveries`, `notification_routes` and the cursor
  `notify_cursor`, each granted to the app role (`AppRoleTest`).
- `services/notifications` keeps serving merchants and customers only.
- Left for later (skipped.md): working hours for the escalation clocks, held payments (High band)
  and certificate expiry warnings (IN-07, with the integration settings), the bank's chat tool
  beyond what its relay does, and per-user mute or quiet hours.
