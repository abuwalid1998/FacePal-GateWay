# services/dashboard-bff (red zone parts: `policy/`, `signing/`)

The bank dashboard's backend-for-frontend (stage U, ADR-0026). One per bank, outside the cells;
the browser talks only to it, and it talks to the FacePal Gateway (gateway-v1) through the edge
as an OAuth client. Roles and maker-checker are decided here, never in the browser.

- `auth/`: OpenID Connect code flow with PKCE against the bank's Keycloak realm
  (`platform/security/keycloak/realm-bank-<tenant>.json`). The ID token must show a second
  factor in `amr` (MFA_REQUIRED otherwise). Sessions (AD-04): 15 minutes idle, 8 hours at most,
  one per user; `__Host-` cookie, HttpOnly, Secure, SameSite=Strict; the table stores only the
  token's SHA-256. Writes also need `X-CSRF-Token` (from `GET /api/me`).
- `policy/` (folder at the service root): the OPA sidecar's bundle. `data.json` is the BRD
  permission matrix, approval rules and role families; `dashboard.rego` reads it;
  `dashboard_test.rego` holds an independent copy of the BRD matrix. `policy/Policy.kt` asks
  OPA before every read and action and **fails closed** (POLICY_UNAVAILABLE).
- `actions/`: maker-checker. `Catalog` maps each action to its gateway-v1 operation and checks
  parameters; `Actions` keeps PENDING / EXECUTING / DONE / FAILED / REJECTED / RETURNED /
  CANCELLED / EXPIRED. The action ID comes from the maker's Idempotency-Key and is the
  Idempotency-Key sent to the gateway; a stuck EXECUTING action is sent again with the same key.
- `signing/`: `X-FacePal-Actor` and `X-FacePal-Checker`, ES256 through Vault Transit key
  `dashboard-bff` (ecdsa-p256, not exportable), 60 seconds, unique `jti`; the checker header
  binds the action ID and the SHA-256 of the exact body.
- `audit/`: append-only `audit_log` (a trigger refuses UPDATE, DELETE, TRUNCATE), hash chained;
  `GET /api/audit/verify` recomputes it. Entries hold IDs and codes, never customer data.

API (the dashboard's own, not a contract: only `web/dashboard` calls it): `GET /auth/login`,
`GET /auth/callback`, `POST /auth/logout`, `GET /api/me`, `POST /api/actions`,
`GET /api/actions[?status=]`, `GET /api/actions/{id}`, `POST /api/actions/{id}/approve|reject|return|cancel`,
`POST /api/actions/approve-bulk` (at most 50), `GET /api/audit/verify`.
`GET /api/actions` marks each PENDING item `may_decide` (asked of the policy; never for your own), so the
approvals inbox lists only what the reader may approve; the BFF still checks again on approve.
Reads (`reads/`, ADR-0027): `GET /api/stats`, `GET /api/payments`, `GET /api/payments/{id}`,
`GET /api/payments/{id}/journey`. Each asks the policy first, passes an allow-listed query to
gateway-v1 and rebuilds the answer from an allow-list of fields: customer identifiers masked for
a masked view, `risk_band` only with `fraud_scores`. Unmasked views are audited (BR-10).
`GET /api/exceptions` (RS-02, RS-03, ADR-0028) adds to each item the fixes its type allows
that the user's roles may start (`allowed_actions`, asked of the policy); the fixes themselves
are actions (`update_exception`, `match_reconciliation`, `adjust_fee`, `write_off_exception`).
`GET /api/integrations/status` (IN-01, ADR-0029) puts first a `gateway` entry measured from the
BFF's own gateway calls (`reads/GatewayHealth.kt`, the last 5 minutes, in memory), then what
the cell reports; with no answer from the gateway it still answers, `reported: false`.
Reports (`reports/`, ADR-0030): `GET /api/reports` (the catalogue cut to what the roles may
run), `POST /api/reports/runs` (Idempotency-Key; RP-01, 03, 04, 05, 30 from gateway-v1
`getReportData`, RP-31 and RP-32 from this BFF's own tables), `GET /api/reports/runs` (your own
runs), `GET /api/reports/runs/{id}` and `/file` (the stored CSV, `X-Content-SHA256`). Each
report's columns are allow-listed; the CSV carries the watermark first and last, and is kept
in `report_runs` with its SHA-256 for 13 months (regulatory 10 years). Runs and downloads are
audited.
`GET /api/events` (LM-01) relays gateway-v1 `streamEvents` as unnamed SSE frames rebuilt from
an allow-list (`reads/Events.kt`); it needs `journey.view`, and the browser reconnects with
`Last-Event-ID` when the gateway ends a stream.

Commands: `./gradlew :services:dashboard-bff:test` (needs PostgreSQL binaries, `vault` and
`opa` on PATH or VAULT_BIN / OPA_BIN; CI sets FACEPAL_REQUIRE_OPA=1),
`./scripts/policies.sh test` for the Rego alone.

Rules:
- Change `policy/data.json` only from the BRD, and change `dashboard_test.rego`'s copy of the
  matrix in the same commit; CatalogTest keeps the catalog, the policy and gateway-v1 in step.
- Never log tokens, the CSRF token, signed headers or customer data.
- Not deployed into the cells: the per-bank deployment (with the OPA sidecar) comes with stage U part 4.
