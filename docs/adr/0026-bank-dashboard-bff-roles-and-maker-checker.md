# ADR-0026: Bank dashboard: where the BFF runs, roles in OPA, maker-checker and the acting user

- Status: proposed (security lead; solution architect; product owner)
- Date: 2026-12-11
- Deciders: solution architect, security lead, payments lead
- Stage: U (U.1, U.2)

## Context
The bank dashboard ([BRD]) is the console a partner bank's staff use to watch, investigate and
fix FacePal payments. The BRD's integration contract sets the shape:
- The browser never talks to the gateway. A backend-for-frontend (BFF) holds the gateway
  credentials, enforces roles and maker-checker, and passes the acting user on every call in
  `X-FacePal-Actor`. Money-moving calls also carry `X-FacePal-Checker` (contracts/openapi/
  gateway-v1.yaml).
- Eleven roles and a permission matrix (V, A, P, M), with forbidden combinations a bank cannot
  grant even to a cloned role (AD-03).
- A maker never approves their own action (BR-09). Each money-moving action has its own
  checker roles and expiry ("Approval (maker-checker) rules").
- Single sign-on with the bank's identity provider and multi-factor login; no local passwords
  for bank users (AD-01). Sessions: 15-minute idle timeout, 8-hour maximum, one active session
  per user (AD-04).
- An audit log of every login, unmasked view, action, approval, export, setting change and
  report run. It is write-once and hash-chained (AD-05, NF-15).
- Masked by default; unmasking is logged (NF-14, access rule 4).

The stage card asks for roles and maker-checker to be enforced in the BFF with OPA, never in
the browser. `services/cell-router/owners.yaml` routed gateway-v1 to a service called
`dashboard-bff` inside the cell. In the BRD, though, the BFF is the bank's side of the gateway,
not the gateway.

## Options considered
1. Where the BFF runs:
   - (a) One service in each cell that serves the browser and implements gateway-v1. Staff
     sessions and the browser would reach into a cell. A cell serves several banks, so one
     bank's staff sessions would share a process with another bank's API.
   - (b) Two services. `services/gateway-api` runs in each cell and implements gateway-v1 for
     the tenant in `X-FacePal-Tenant`. `services/dashboard-bff` runs once per bank (NF-22), in
     FacePal's region or the bank's data centre. It holds that bank's gateway client
     credentials and staff sessions, and calls gateway-v1 through the edge like any client.
2. How roles are checked:
   - (a) In Kotlin.
   - (b) Rego in an OPA sidecar next to the BFF, with the permission matrix as data and
     `opa test` over every matrix cell.
   - (c) Rego compiled to WebAssembly and run inside the JVM.
3. How the acting user reaches the gateway:
   - (a) User ID and role in plain headers, trusted because the BFF's client credentials are.
   - (b) A short-lived compact JWS per call, signed by the BFF's key in Vault Transit, which
     the gateway verifies against the key registered for that bank.
4. Where approvals live:
   - (a) Only at the gateway.
   - (b) In the BFF, with the gateway checking again.

## Decision
- **1(b): two services.** The `gateway-v1` owner in `owners.yaml` becomes `gateway-api`
  (`streamEvents` stays with notifications, ADR-0018; `resendMerchantWebhook` reaches
  notifications through gateway-api, see the stage U part 2 notes).
  `dashboard-bff` is a client of the edge (OAuth 2.0 client credentials, ADR-0012). The browser
  reaches only the BFF, which serves `web/dashboard`.
- **2(b): OPA sidecar.** `services/dashboard-bff/policy/` (the sidecar's bundle) holds the Rego:
  - the eleven roles;
  - the matrix as data;
  - the role families and their forbidden permissions;
  - the maker-checker table;
  - the masking rules.
  The tables are `data.json`, loaded at `data.facepal.dashboard_tables`, apart from the rules'
  package `facepal.dashboard`, so a rule never reads itself. The tests type the BRD matrix again,
  independently, and compare all 264 cells.
  The BFF asks `POST /v1/data/facepal/dashboard/decision` before every read and action and
  refuses when OPA does not answer (fail closed). `opa test` runs in `make test` and checks
  each role against each permission in the matrix. 2(c) was rejected because it adds a Wasm
  runtime and makes the policy harder to debug.
- **3(b): signed actor and checker.**
  - The BFF signs ES256 with Transit key `dashboard-bff` (ecdsa-p256, not exportable).
  - `X-FacePal-Actor` claims: `iss` = `dashboard:<tenant>`, `aud` = `facepal-gateway`, `sub`
    (user), `role`, `base` (part 2 notes), `tenant`, `op` (operation ID), `iat`, `exp` (60 s) and `jti`.
  - `X-FacePal-Checker` adds `action` (the BFF's action ID) and `req`, the SHA-256 of the
    request body, so an approval cannot be reused for another body.
  - The gateway verifies both headers against the public keys in the bank's tenant file
    (`dashboard.actor_keys`). It refuses a checker equal to the maker, or a role that may not
    act or approve that operation. 3(a) was rejected: one stolen client secret would let
    anyone act as any user.
- **4(b): approvals in the BFF.**
  - A money-moving request becomes a `PENDING` action with the maker, reason code, note and an
    expiry from the maker-checker table (30 minutes or 24 hours).
  - The checker sees the full request and can approve, reject or send it back. Expired
    actions return to the maker. Bulk approval covers at most 50 actions of one type, each
    logged.
  - Only an approved action is sent to the gateway, with `Idempotency-Key` = the action ID, so
    sending it twice has one effect (RS-04).
- **Sign-in.**
  - One Keycloak realm per bank (`bank-<tenant>`), brokered to the bank's identity provider
    (OIDC or SAML). Multi-factor login is required (OTP or WebAuthn). The eleven roles are
    realm roles.
  - The BFF runs the authorisation code flow with PKCE and keeps the tokens on the server. The
    browser holds only a `__Host-` session cookie (HttpOnly, Secure, SameSite=Strict).
  - The BFF refuses an ID token whose `amr` shows no second factor.
  - A new sign-in ends the user's other session.
  - The sandbox realm has synthetic users only; a live bank's realm has no local users.
- **Audit.** `audit_log` is append-only:
  - each row stores the SHA-256 of the previous row's hash and its own content;
  - a trigger refuses UPDATE and DELETE, and the BFF's database role has no grant for them;
  - `GET /api/audit/verify` recomputes the chain.
  Unmasked views are counted per user per day (BR-10).

## Implementation notes (stage U part 1)
Choices made while building `services/dashboard-bff`, recorded here as CLAUDE.md asks:
- **Action ID from the Idempotency-Key.** The action ID is a hash of tenant, maker and the
  maker's Idempotency-Key, so a repeated request finds the same action, never a second one.
  Wrapping the gateway call in the generic idempotency table was rejected: a crash after the
  gateway answered would roll back the action and a retry would send a new key.
- **Stuck calls are sent again, not failed.** A gateway timeout, 5xx or 429 leaves the action
  `EXECUTING`; a sweep sends it again with the same key and freshly signed headers, up to 10
  times, then marks it `FAILED`. The approval itself is never repeated.
- **The policy names the role.** Act and approve decisions return `role`, the user's role that
  grants them (the first in sorted order); the signed header carries that one role.
- **Callback page, not a redirect.** `/auth/callback` answers with a page that moves to `/`:
  after the identity provider's cross-site redirect, browsers would not send the new
  SameSite=Strict cookie on a 302's next request. The sign-in cookie itself is SameSite=Lax.
- **CSRF token as well.** Writes carry `X-CSRF-Token` from `GET /api/me`, in addition to
  SameSite=Strict, for browsers or proxies that do not honour SameSite.
- **The elevated flag** for the write-off checker is a realm user attribute,
  `dashboard_elevated`, mapped into the ID token; the policy reads it as `input.user.elevated`.
- **One session per user is enforced twice:** Keycloak's `user-session-limits` and the BFF's
  own session table, which ends the older session at sign-in.
- **Bulk approval** refuses a batch that mixes action types (BULK_MIXED_TYPES).
- **The audit chain head.** `audit_head` keeps each tenant's last position and hash, locked
  while appending; verification compares it with the last entry, so a deleted tail shows.
  The grant-level refusal (no UPDATE or DELETE for the BFF's database role) comes with the
  Vault database role in part 4.
- `change_user_roles` is decided by the policy but not run yet: it changes Keycloak, not the
  gateway, and comes with the Administration module.

## Implementation notes (stage U part 2)
Choices made while building `services/gateway-api` and `libs/go/actor`:
- **The resend goes through gateway-api.** `resendMerchantWebhook` is a maker action, so it
  must pass the actor check. Options: (a) notifications verifies the headers itself; (b) the
  router sends it to gateway-api, which verifies and forwards it to notifications unchanged.
  (b) was chosen: one service verifies every dashboard action, and notifications keeps its
  API. `streamEvents` is a read and stays routed straight to notifications.
- **A `base` claim.** A bank may define custom roles (BRD "Administration"), which the
  gateway does not know. The signed headers carry `role` (what the user holds) and `base`
  (the standard role it derives from); the gateway checks `base`. `base` defaults to `role`.
- **The gateway's table is generated.** `services/gateway-api/operations.json` is built from
  gateway-v1 (which operations carry `X-FacePal-Actor` and `X-FacePal-Checker`) and the BFF's
  policy data (which base roles may make and check each action); a test fails when it is
  stale. Several dashboard actions share one operation (the three exception updates), so the
  gateway checks the union of their roles; the BFF's policy makes the finer decision. An
  operation that carries an actor but that no action names is refused (OPERATION_NOT_PERMITTED).
- **Owners are added one by one.** `upstreams.yaml` names the cell service and path prefix
  for each operation; until an owner serves an operation (under `/internal/gateway`), the
  gateway verifies the call and answers 501 OPERATION_NOT_AVAILABLE. Owners receive the
  verified identities as plain `X-FacePal-Actor-Sub|Role|Base` and `X-FacePal-Checker-…`
  headers and never the signed ones; gateway-api deletes any such header that arrives.
- **Only the bank's dashboard client.** gateway-api refuses any caller but the OAuth client
  named in the bank's `dashboard.client_id` (NOT_THE_DASHBOARD_CLIENT), so the bank's
  connector credentials cannot read the dashboard API. Reads carry no actor: the BFF decides
  them with the policy and audits them.
- **Replay** is refused by storing each `jti` until its `exp` (table `actor_replay` in
  database `gateway_api`, swept each minute). A database error answers 503, never a pass.

## Consequences
- The gateway trusts no header it cannot verify. A compromised BFF can still act as its own
  bank's users, but not as another bank's, and money still needs two different signed users.
- Each bank's tenant file gains a `dashboard` block with the BFF's public keys. Rotating the
  key is a tenant-file change reviewed like any other.
- `make test` needs the `opa` binary. CI downloads a pinned, checksum-verified release.
- The BFF has its own database (sessions, actions, audit, report runs, settings versions).
  Payments, face checks, fraud and exceptions stay at the gateway, in the bank's cell.
- Follow-ups in stage U: `gateway-api` (part 2), `web/dashboard` (part 3), and exceptions,
  reports and integrations (part 4). SIEM forwarding of the audit log (AD-06) is with the
  deployment in part 4.
