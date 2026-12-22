# ADR-0071: The audit log's addresses and values, and every time on the bank's clock

- Status: accepted
- Date: 2026-12-22
- Deciders: product owner, security lead
- Stage: U (follows ADR-0026, ADR-0031, ADR-0045)
- Related: BRD AD-05, AD-06, AD-07, NF-15, RP-32, OV-02

## Context

AD-05 asks for the user, time, IP address and the values before and after. The log had neither the
address nor the values, because both change what the chained hash covers. Forms with a date and
time read them on the device's clock while the pages showed times in a fixed zone, Asia/Hebron.

## Options

1. Old entries: (a) a version per entry, each with its own hash rule; (b) hash everything again.
2. Values: (a) only what differs, from a list of parameters somebody decided on; (b) the whole request.
3. The address: (a) the last entry of `X-Forwarded-For`; (b) the first.

## Decision

1(a), 2(a), 3(a).

- `audit_log.v` is 1 for entries made before this and 2 from now on. Version 2 also hashes itself,
  `client_ip` and `change_values`. `GET /api/audit/verify` checks both; the chain does not break.
- What the dashboard changes itself (settings, routes, roles, users, maintenance) is logged with
  both values when it is done. An action through the gateway is logged with the values it asks for
  when it is proposed; the service that owns the value keeps its own history of what it was.
- `Catalog.NOT_AUDITED` names what is left out: notes, titles, evidence, watchlist entries, lists
  of payments, integration settings. A test fails for a new parameter until somebody decides.
- A change longer than 4,000 characters keeps the changed names and a SHA-256.
- Only the edge reaches the BFF (its network policy) and Envoy adds the peer it saw as the last
  entry, so nothing a client writes counts. The dashboard's own entries (`system`) have no address.
- The SIEM message gains `ip`, `change` and `v`. RP-32 gains the columns `client_ip` and `change`, last.
- `/api/me` gives the bank's time zone. Every page shows times on it, every form reads them on it
  and says so, reports and statistics count days in it. Asia/Hebron until the bank sets one.

## Options rejected

- 1(b): rewriting an append-only log is what the chain exists to show.
- 2(b): requests carry free text, which may name a customer.
- 3(b): the first entry is whatever the client sent.

## Consequences

- An address behind the bank's own proxy is the proxy's.
- A SIEM rule that recomputes the hash must follow `v`.
- Staff addresses are personal data: they follow the audit log's retention, and only the roles that
  read the audit log see them. Service logs still do not carry them.
