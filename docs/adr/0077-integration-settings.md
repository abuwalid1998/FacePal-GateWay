# ADR-0077: The bank's connection settings live in the engine, as references and limits

Date: 2026-12-22. Status: accepted. Stage U, module 8 (Integrations). Security review needed.

## Context

IN-04 to IN-07: a settings form per connection, versioned with rollback, a second engineer's
approval, no secret ever shown, and warnings 30, 14 and 7 days before something expires. The
policy had `change_integration`, but no service owned `getIntegrationSettings` and
`putIntegrationSettings`.

## Options

1. Owner: (a) the transaction engine; (b) the BFF; (c) a new service.
2. Fields FacePal does not work with: (a) keep them, marked as the bank's record; (b) leave them out.
3. Keys: (a) only the reference to where the bank keeps one; (b) accept a key and store it in Vault.
4. Rollback: (a) a new approved version with old values; (b) switch back at once.
5. Test connection: (a) one heartbeat to the connector now; (b) a test payment.
6. Where the field rules live: (a) with the owner, sent to the form; (b) in each layer.

## Decision

1(a), 2(a), 3(a), 4(a), 5(a), 6(a).

- The engine watches the connections (`IntegrationMonitor`), so it is the one that uses the iBURAQ
  limits: answer expected within, slow after, unknown payments before a warning. They apply to the
  bank's own status from the next check. The other fields are shown under "Kept for your records",
  so nobody believes that changing them moves money or reroutes a file.
- A reference starts with `vault:`, `hsm:` or `bank:`. FacePal never resolves one. The BFF and the
  engine both refuse a value that looks like a key, a token or a password, the BFF before the
  proposal is stored, and neither repeats it in the answer.
- Versions are append-only. A change names the version it was made from; if another was approved
  meanwhile, the engine answers 409 VERSION_CHANGED.
- The connection test calls the connector's heartbeat, which changes nothing. Only a role that may
  change the settings can run it, and it is audited. Connections FacePal never calls (iDplus, the
  liquidity account, the follow-up unit) answer 409 NOT_TESTABLE and show no button.
- Expiry dates, with the name of the connection and nothing else, go with the integration status
  the BFF already polls, so the certificate warnings' plan is reused.

## Consequences

- **Not settings here, on purpose.** Transaction caps stay in the Fraud centre's rules (FD-08),
  the inquiry schedule is iBURAQ's, and the app's thresholds, oldest version and fallback stay
  FacePal's (ADR-0060). The reconciliation file's hour and format are records: the bank's connector
  decides when it sends the file (ADR-0035).
- Deploy the transaction engine before gateway-api and the BFF; until then the section says the
  settings could not be loaded.
- `settings` in an action is now kept in the audit log, as IN-05 asks for before and after values.
