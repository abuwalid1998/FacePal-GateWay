# ADR-0031: Dashboard role changes, the audit log's database role, SIEM forwarding and actor keys

Status: Accepted (stage U part 4)
Deciders: solution architect, security lead, the bank's identity and SOC owners
Related: ADR-0011 (security foundations, Vault database credentials), ADR-0026 (dashboard BFF,
roles, maker-checker, actor headers), BRD AD-01, AD-02, AD-03, AD-05, AD-06, NF-15

## Context
Four things were still missing before a bank's dashboard could go live:

- AD-02 asks that users get roles only with a second administrator's approval: "an unapproved
  role change has no effect". The policy already names `change_user_roles` (makers and checkers
  ADM, 24 hours), but nothing carried it out. Roles live in the bank's Keycloak realm. Users
  sign in through the bank's identity provider, and `identityProviderMappers` with
  `syncMode: FORCE` turn the bank's `facepal-<code>` groups into realm roles at every sign-in.
  A FORCE mapper also takes away a role it maps when the claim is missing.
- AD-05 asks that audit entries "cannot be edited or deleted by any role". A trigger refuses
  UPDATE, DELETE and TRUNCATE, and the hash chain shows any edit. But the BFF logs in as a member
  of the database's owner role, and an owner can switch the trigger off.
- AD-06 and NF-15 ask that audit entries reach the bank's SIEM within 60 seconds, over syslog
  or HTTPS.
- gateway-api trusts only the actor keys in the bank's tenant file (`dashboard.actor_keys`),
  and they were empty. configure.sh made no Transit signing key for the BFF, and its Vault
  policy template allowed encrypt, decrypt and HMAC but not signing.

## Options considered
1. How an approved role change reaches Keycloak:
   - (a) Map the realm role directly to the user through the admin API. The next sign-in
     through the bank's identity provider undoes it: the FORCE mapper removes a role whose
     group claim is missing.
   - (b) Keep grants in the BFF's own table and add them to the token's roles at sign-in. Then
     two places decide a user's roles, and Keycloak no longer shows the truth.
   - (c) One Keycloak group per role, `dashboard-<code>`, holding that realm role. The BFF
     adds or removes a group membership once the action is approved. Mappers never touch
     roles that come from groups, so the change lasts. Roles from the bank's directory are
     still changed at the bank.
2. Who may write the audit log in the database:
   - (a) Keep the owner login and rely on the trigger.
   - (b) Two logins from Vault. The migration job is a member of `<db>_owner`. The pods are
     members of `<db>_app`, which the migrations give SELECT and INSERT on `audit_log` and
     nothing else on it. Not being the owner, the app role cannot alter the table or its
     trigger.
3. SIEM transport:
   - (a) HTTPS with a JSON body, one request per batch.
   - (b) RFC 5424 syslog over TLS (RFC 5425), with octet-counted frames (RFC 6587).
4. Actor keys:
   - (a) One Transit key, `dashboard-bff`, for every bank.
   - (b) One key per bank, `dashboard-bff-<tenant>`. A tool reads the public halves from Vault
     and writes them into that bank's tenant file. The change goes in by pull request.

## Decision
1. (c) Keycloak groups:
   - **Realm setup.** Each realm gets eleven groups, `dashboard-adm` to `dashboard-exe`, and a
     client `dashboard-bff-admin`. That client has a service account only: no browser flow, no
     direct grants, not public. Its service account holds only `view-users`, `manage-users`
     and `query-groups` from realm-management. Keycloak lets an administrator map only the
     roles it holds itself, so the account cannot give anyone realm-management rights.
   - **Checks at proposal.** `admin/UserRoles` checks a proposal before it is stored. The
     target must be a Keycloak user ID, and nobody may change their own roles. The `grant`
     and `revoke` lists may name only standard roles or the bank's cloned roles. At least one
     role must be named, and no role may be in both lists.
   - **On approval.** The BFF reads the user's groups, which is the "before" value. It looks
     up each group, adds or removes the memberships (both idempotent, so a retry changes
     nothing twice) and ends the user's sessions in Keycloak and in the BFF. It audits
     `user.roles` with the before and after role lists (AD-05).
   - **Failures.** Keycloak down: the action stays EXECUTING and is retried. Unknown user or
     missing group: FAILED, and nothing is changed.
   - **Paths.** The client builds only these paths, and each ID is checked against a pattern
     first.
2. (b) Separate migration and runtime logins:
   - **Bootstrap.** Each bank's BFF has its own database, `dashboard_bff_<tenant>`, created
     with two NOLOGIN roles, `dashboard_bff_<tenant>_owner` and `dashboard_bff_<tenant>_app`.
   - **Vault roles.** configure.sh writes two Vault roles per bank, and a policy, Kubernetes
     role and Transit key for each:
     - `dashboard-bff-<tenant>`: a login in the app role.
     - `dashboard-bff-<tenant>-migrate`: a login in the owner role, which runs
       `SET role = owner`, so tables belong to the owner role and not to a login Vault later
       drops.
   - **Owner logins elsewhere.** Every service's owner logins now get the same `SET role`.
     Before, a table created through one lease belonged to that login until the lease ended,
     and a second lease could not alter it.
   - **Migration V4.** It grants the app role, given as the Flyway placeholder `app_role`,
     exactly what the BFF needs. It also revokes CONNECT on the database from PUBLIC, so
     another bank's login cannot even connect.
   - **Checks.** `AppRoleTest` checks the refusals and that every table has a grant.
     test-dynamic-creds.sh checks the whole flow against a real Vault and PostgreSQL with two
     banks. The migration job itself (an Argo CD pre-sync hook) comes with the per-bank
     deployment.
3. (b) Syslog over TLS:
   - **Format.**
     - Facility 13 (log audit) and severity notice.
     - MSGID is the event.
     - Structured data `facepal@32473` holds tenant, position, id, user, roles, object,
       outcome, unmasked, trace, prev and hash. 32473 is the example enterprise number in
       RFC 5612; a bank may ask for a registered one.
   - **TLS.** TLS 1.2 or 1.3 with the host name checked. The CA can be given as a PEM file.
   - **Delivery.** Every 5 seconds the forwarder sends what follows `siem_cursor`. It moves the
     cursor only after the whole batch is written, and holds the cursor row with
     `FOR UPDATE SKIP LOCKED`, so one replica sends at a time.
   - **Repeats.** Delivery is at least once. A repeat carries the same `id` and hash.
   - **Lag.** `dashboard_siem_lag_seconds` shows the age of the oldest entry not yet
     forwarded. Alert above 60.
4. (b) One key per bank:
   - **Signing.** Each bank's BFF signs with `dashboard-bff-<tenant>` (`dashboard-bff.transit.key`),
     so the `kid` is `dashboard-bff-<tenant>-v<n>`.
   - **Publishing.** `libs/go/actor/cmd/actor-keys -tenant <t> -write` reads the key's
     versions from Vault (public halves only) and checks each is a P-256 key. It replaces only
     `dashboard.actor_keys` in the tenant file and checks the file reads back with those keys.
     Run it again after each rotation.

## Consequences
- A bank administrator's change takes effect at the user's next sign-in. The user's open
  sessions end when the change is applied.
- A role that comes from the bank's directory cannot be taken away in the dashboard. The
  revoke removes only the dashboard group, and the user page must show where each role comes
  from. That page comes with the users screen.
- **Database bootstrap.** Creating a bank's database now also means creating its two roles and
  granting them to Vault's admin login. This is written in configure.sh.
- **New tables.** Every new BFF table needs a grant to the app role in its migration;
  `AppRoleTest` fails otherwise.
- **SIEM failures.** If the SIEM is down, entries wait in the database and nothing is lost.
  The lag metric shows how far behind it is.
- **Key rotation.** Rotating a bank's signing key takes a pull request to its tenant file
  before the new version is used. Old versions stay until min_available_version trims them.
- **Security review.** This change touches `platform/security/` (Vault configuration and
  policies, the Keycloak realm) and `libs/go/actor`, so it is flagged for the security lead's
  review.
