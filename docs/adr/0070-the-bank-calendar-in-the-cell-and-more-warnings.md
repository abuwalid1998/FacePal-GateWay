# ADR-0070: The bank's working time in the cell, held payments, expiring certificates and quiet hours

- Status: accepted
- Date: 2026-12-22
- Deciders: product owner, fraud lead, security lead
- Stage: U (follows ADR-0028, ADR-0041, ADR-0045, ADR-0046)
- Related: BRD BR-13, AD-07, IN-07, FD-03, NT-01 to NT-03, "Business rules and service levels"

## Context

The BRD gives some service levels in working hours or business days: P2 fraud alerts, EX-07,
EX-08 and expiring certificates. The bank's business days and holidays lived only in the
dashboard's settings, so every clock ran around the clock. The settings had no working hours.
Held payments and expiring certificates raised no notification, the dashboard read only the first
100 open alerts and exceptions, and a route could not keep quiet at night.

## Options

1. Who counts working time: (a) each service that owns a clock, given the calendar; (b) the
   dashboard, which recomputes the due times the cell returns.
2. How the cell gets the calendar: (a) a gateway-v1 write, signed by the maker and checker who
   approved it; (b) a field in the tenant file, changed by FacePal.
3. A bank without working hours: (a) its clocks run around the clock as before; (b) 08:00 to 16:00.
4. Where a certificate's end comes from: (a) the heartbeat's own connection; (b) a list kept by hand.

## Decision

1(a), 2(a), 3(a), 4(a).

- `WorkCalendar` (libs/kotlin-common) is the one place that adds working time or finds the close of
  a business day. It follows the bank's own time zone when clocks change.
- gateway-v1 gains `PUT /calendars/{clock}` (`putBankCalendar`): `exceptions` is served by the
  transaction engine, `fraud` by the risk engine. Both keep the newest approved calendar
  (`approved_at` orders them), so a late retry changes nothing. Holidays carry no names.
- The settings gain `work_start` and `work_end`. An approved change goes to both clocks first,
  under the action's ID, and is in force on the dashboard only when both took it. A cell that does
  not answer is asked again, like any action. If a change fails after one clock took it, the action
  shows FAILED, and proposing it again puts both right. A version from before this ADR has no
  working hours and cannot be rolled back to: nobody approved hours for it.
- P2: 15 working minutes and 4 working hours. EX-07: due at the close of the next business day.
  EX-08: at the close of the third. In the dashboard, "acknowledge within" for EX-07 (1 hour), EX-08
  (4 hours) and a certificate (1 business day) counts working time. P1, EX-01, EX-04, held
  payments and services Down stay around the clock. What was raised before a change keeps its time.
- A held payment tells FRA at once, as critical, and FRM if nobody acknowledged it 15 minutes
  after the hold began.
- `IntegrationStatus.certificate_expires_at` (additive) is the end of the connector's own certificate or
  of the engine's client certificate, whichever is sooner, as the heartbeat's TLS connection shows
  it. ENG is told 30, 14 and 7 days before; the last one goes to the new contact `ENG_LEAD` after a
  business day without an acknowledgement. A renewed certificate ends the warnings.
- Lists are read to the end, 100 at a time, up to 2,000 items. Nothing is resolved from a list that
  was not read whole.
- A route may have quiet hours in the bank's time zone (UTC until it sets one). Critical messages
  ignore them; the others wait for the end.

## Options rejected

- 1(b): the queue's order, the escalations and the reports use the due times in the cell; two answers
  would disagree.
- 2(b): the bank's administrators own the calendar (BR-13), and two of them must approve it.
- 3(b): FacePal would invent a bank's working hours.
- 4(b): a list goes stale; the connection cannot.
- Muting per person: a role's notification is acknowledged by one person for the role, so a mute
  could leave everyone thinking somebody else saw it. The bank's relay knows who is on duty.

## Consequences

- The transaction engine (V17, V18) and the risk engine (V11) get migrations; the dashboard needs none.
- Only the connector's connection has a certificate date. Certificates cert-manager renews are
  watched by FacePal's own alert `FacePalCertificateExpiringSoon`.
- An administrator must give working hours once before the calendar counts.
