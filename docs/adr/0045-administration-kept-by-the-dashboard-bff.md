# ADR-0045: The dashboard BFF keeps Administration

Status: Accepted (stage U part 5e)
Deciders: security lead (dashboard policy, Keycloak, audit), head of operations (settings,
maintenance windows), the bank's dashboard administrator (users and roles)
Related: ADR-0026 (BFF, policy, maker-checker), ADR-0029 (integration status), ADR-0031
(Keycloak role changes, audit role, SIEM), ADR-0032 (one BFF per bank), BRD "Administration and
audit (AD)" and "Integration requirements (IN)"

## Context
The Administration module is the last of the bank's own consoles. Part of it exists: sign-on with
a second factor (AD-01), sessions (AD-04), the append-only audit log and its SIEM forwarding
(AD-05, AD-06), and `change_user_roles`, which adds or removes `dashboard-<role>` groups in the
bank's Keycloak realm once a second administrator approves (AD-02, ADR-0031). The policy already
refuses a custom role that holds a permission forbidden for its family (`define_role`, AD-03) and
reads the bank's custom roles from the BFF's `custom_roles` table. What is missing is a screen for
any of it, and:

- AD-02 listing the bank's users with their roles and where each comes from, and disabling one;
- AD-03 creating and changing the bank's cloned roles;
- AD-05 reading the audit log;
- AD-07 the bank's settings (name, logo, time zone, currencies, business days and holidays,
  masking rules), with "holidays affect business-day service levels";
- IN-08 maintenance windows per service that suppress alerts.

Everything here is about the bank's own console. None of it is in a cell: users live in the bank's
realm, roles and the audit log in the BFF's database (one per bank, ADR-0032).

## Options considered
1. Where Administration runs: (a) in the BFF, with no gateway-v1 operation; (b) a new
   gateway-v1 administration API in the cell.
2. Where a role comes from (AD-02): (a) say "bank directory" for a role the bank's identity
   provider maps at sign-in (a direct realm-role mapping) and "dashboard" for a `dashboard-<role>`
   group the dashboard granted; (b) show roles without their source.
3. Users the dashboard has never seen (AD-02 "create"): (a) create them in Keycloak with roles
   before their first sign-in; (b) let them appear at their first sign-in through the bank's
   identity provider, then grant roles. AD-01 says no local passwords exist; a pre-created user
   would be a local account until the provider links it.
4. Disabling a user: (a) an action with a second administrator (`disable_user`, `enable_user`)
   that sets the Keycloak user disabled and ends their sessions; (b) at once, without a checker.
5. Cloned roles (AD-03): a usable clone needs a realm role and a `dashboard-<name>` group in
   Keycloak. (a) The BFF creates them, which needs `manage-realm` for its admin client; (b) the
   dashboard keeps the clone's definition (`change_custom_role`, checked by the policy's
   `define_role` and approved by a second administrator) and the realm role and group come from
   the realm configuration, as the standard ones do; the page says when a clone has no group yet.
6. Bank settings (AD-07): (a) in the tenant file (`tenants/`, FacePal's configuration, changed by
   FacePal staff); (b) in the BFF, versioned, changed by an action with a second administrator,
   with history and rollback (IN-05's rule for settings).
7. Maintenance windows (IN-08): (a) in the cell's integration status service; (b) in the BFF,
   which already rebuilds the status answer (ADR-0029): inside a window the service shows
   MAINTENANCE beside what was measured, and the health strip raises nothing for it.
8. Who approves a window: (a) nobody; (b) a second engineer, as for an integration change
   (`change_integration`). Ending a window early hides nothing, so it needs no checker.

## Decision
1(a), 2(a), 3(b), 4(a), 5(b), 6(b), 7(b), 8(b) for scheduling and none for cancelling.

New dashboard actions, all run by the BFF itself (`operation: null`, never through gateway-api):

| Action | Permission | Makers | Checkers |
|---|---|---|---|
| `disable_user`, `enable_user` | `admin.users_roles` | ADM | ADM |
| `change_custom_role` | `admin.users_roles` | ADM | ADM |
| `change_bank_settings` | `admin.users_roles` | ADM | ADM |
| `schedule_maintenance` | `integrations.pma` | ENG | ENG |
| `cancel_maintenance` | `integrations.pma` | ENG | none |

The BRD's matrix has no row for settings or windows: bank settings go with the administrator's
only permission, windows with the PMA integration permission of the engineers who run the
services. Nobody disables themselves or changes their own roles. A change of settings records
the whole new version; rollback proposes an earlier version again, through the same approval.

Reads: `GET /api/admin/users`, `GET /api/admin/roles`, `GET /api/admin/settings` (current version
and history), `GET /api/audit` (newest first, by event, user and time; reading it is itself an
audit entry) and `GET /api/integrations/maintenance`.

## Consequences
- No contract changes: gateway-v1 and the cells are untouched.
- The BFF's Keycloak admin client now lists users and their realm roles and sets a user enabled
  or not; it still has no realm management, so it cannot create roles or groups.
- "Holidays affect business-day service levels" is not met yet: the settings hold business days
  and holidays, but the exception and alert service levels in the cells still run on the clock
  (skipped.md). The logo and masking rules are not settings yet: masking stays the policy's
  (rule 4), and an uploaded logo would need a file store the CSP allows.
- The audit log has no client IP and no before and after values yet (AD-05); adding them changes
  the hashed fields, so it needs a new chain version (skipped.md).
- A maintenance window changes only what the dashboard shows and alerts on; the cells measure as
  before.
