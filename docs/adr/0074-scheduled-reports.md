# ADR-0074: Scheduled reports run as their owner and stay in the dashboard

Date: 2026-12-22. Status: accepted. Stage U, part 5h.

## Context

RP-F2 (must): "Schedule reports with recipients, format and delivery by email, SFTP or in-app.
Scheduled runs deliver within 10 minutes of the set time."

## Options

1. Whose access a run has: (a) the owner's roles at that moment; (b) those they had when they
   saved it; (c) a service identity.
2. Email: (a) a notification with a link, through the bank's relay; (b) the file attached.
3. Recipients: (a) roles; (b) addresses.
4. SFTP client: (a) Apache MINA SSHD; (b) the `sftp` program in the image.

## Decision

1(a), 2(a), 3(a), 4(a).

- `report_schedules`: daily, weekly or monthly (day 1 to 28) at a time on the bank's clock, over
  the day, 7 days or calendar month before; format, language, roles, SFTP or not. 20 active a user.
- The service looks for due schedules every 30 seconds; one replica claims each. The run's ID comes
  from the schedule and the due time, so nothing runs twice. Missed times are caught up one by one.
- Before a run the owner's account and roles are read from Keycloak. Account off, role lost, or
  saved report deleted: the schedule stops for good, is audited, and the owner is told. Then the
  policy is asked as for any run.
- A recipient role must be one that may read the report. Its holders are notified, may open that
  run, and the policy is asked again when they do. Emails follow the bank's notification routes
  (ADR-0046, quiet hours included) and carry the run's ID and a link.
- SFTP is offered when the bank has a server set up (`sftp` in the chart): pinned host key, key from
  Vault, network policy open to that network only. A hash file goes first, then the file under a
  temporary name that is renamed. Tried for a day; then the owner is told.
- Keycloak, the gateway or a morning's build not ready: asked again after 1, 2, 4, 8, then every 16
  minutes, for 6 hours. Then the owner is told and the next run stands.

## Options rejected

- 1(b): somebody who moved to another team would keep getting its figures. 1(c): it could read
  everything, and a schedule could be used to get a report one may not run.
- 2(b): an email leaves the masking, watermark check and audit behind.
- 3(b): an address outlives the job that justified it.
- 4(b): a shell in the image, and passwords or keys on a command line.

## Consequences

- A role with no email route gets no email: the bank adds a route for NORMAL messages if it wants one.
- A schedule set before 06:00 for a report built each morning waits for the build.
- One more library in the BFF: Apache MINA SSHD.
