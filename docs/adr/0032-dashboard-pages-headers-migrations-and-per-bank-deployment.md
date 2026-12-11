# ADR-0032: Dashboard pages, security headers, migrations and the per-bank deployment

Status: Accepted (stage U part 4)
Deciders: solution architect, security lead, platform lead
Related: ADR-0011 (Vault database credentials), ADR-0026 (dashboard BFF), ADR-0031 (database
roles, SIEM, actor keys), BRD AD-04, AD-05, AD-06

## Context
The bank dashboard was built and tested, but it could not run anywhere except a developer's
machine:

- Nothing served the pages. web/dashboard builds static files, and the BFF's session cookie is
  `__Host-` with SameSite=Strict, so the pages and the API must share one origin.
- No security headers were set. The pages show payments and take approvals, so they must not be
  framed, must not run injected scripts, and must not leak URLs in the Referer header.
- Flyway ran when each pod started, as the same login that serves requests. ADR-0031 split the
  database into an owner and an app role, so the pods can no longer migrate, and nothing else
  could.
- The OPA sidecar had no image, and there was no chart, no Argo CD application and no edge
  listener for a dashboard. The services ApplicationSet deploys only into the cells, and a
  dashboard belongs to one bank, not to a cell.

## Options considered
Pages:
1. A separate static host or CDN for the pages, with the API on another hostname. This needs
   CORS and a cross-site cookie, which loses SameSite=Strict and the `__Host-` prefix.
2. **The BFF serves the pages from its own origin (chosen).** The image builds web/dashboard and
   copies the files in. `/assets/**` is cached for a year (the file names carry a hash).
   Any other first path segment that is not `api`, `auth`, `assets` or `actuator` returns
   `index.html` with `no-cache`, so the React routes work on reload.

Security headers:
1. Set them at the edge (an Envoy Gateway policy). The browser tests would then run without
   them, so a page change that breaks the CSP would pass CI.
2. **One file, `security-headers.json`, read by both the BFF and the browser tests' mock server
   (chosen).** A filter in the BFF sets the headers on every response, the API's included. The
   browser tests fail on any `securitypolicyviolation`. The policy is strict:
   `default-src 'none'`, scripts, styles, images, fonts and connections from `'self'` only,
   `frame-ancestors 'none'`, `base-uri 'none'`, `form-action 'self'`. HSTS is set for two
   years, along with `nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, a
   Permissions-Policy that turns off the camera, microphone, geolocation and payment, and
   same-origin COOP and CORP.

Migrations:
1. Flyway when each pod starts, as the owner. That breaks ADR-0031: the pods could switch off
   the audit trigger.
2. A Kubernetes init container in each pod. Every replica would hold owner credentials.
3. **A migration-only mode of the same image (`FACEPAL_MIGRATE_ONLY=true`), run as an Argo CD
   PreSync Job (chosen).** The Job uses its own service account and the Vault role
   `dashboard-bff-<id>-migrate`, so only the Job gets the owner login. The pods run with Flyway
   off and the role `dashboard-bff-<id>`. A schema change therefore lands before the new pods
   start. The role name passed to the migrations is checked (`^[a-z][a-z0-9_]{0,62}$`).

Policy sidecar:
1. Mount the Rego from a ConfigMap. Anyone who can edit ConfigMaps in the namespace could
   change the permission matrix, and the change would not be signed.
2. **An OPA image with `dashboard.rego` and `data.json` built in (chosen):**
   `services/dashboard-bff/policy/Dockerfile`, built, signed and admitted like any other
   image. The API listens on loopback only, and health checks use port 8282. The build workflow
   now names a nested image by its path (`dashboard-bff-policy`) instead of its last folder
   (`policy`).

Deployment:
1. Put the BFF in each cell through the base chart. A bank's dashboard would follow the cell's
   ApplicationSet, share the cell's namespace and its default network rules, and it is not a
   cell service.
2. **A dedicated chart, `platform/charts/dashboard-bff`, with one release per bank in namespace
   `dashboard-<id>` (chosen).** The `dashboards` ApplicationSet crosses `tenants/*.yaml` (only
   banks with `dashboard.client_id`) with the bank's cell file to find the cluster. It sets
   `tenant` and `clientId`, then reads `services/dashboard-bff/deploy-bank/values.yaml` (the
   images) and `deploy-bank/<id>.yaml` if it exists (the bank's SIEM). Its own AppProject
   deploys only into `dashboard-*` and allows no cluster-wide objects. The namespace is labelled
   `facepal.io/zone: dashboard`. Kyverno then adds default-deny networking and requires signed
   images by digest there, as it does in the cells.

Reaching the BFF and from it:
- The edge gets a third listener, `dashboards`, for `*.dashboard.<domain>` with its own wildcard
  certificate. Only HTTPRoutes from namespaces in the dashboard zone may attach to it. Each
  bank's route claims `<id>.dashboard.<domain>`. The edge does not check a JWT here, because the
  BFF runs its own OpenID Connect sign-in. The realm's redirect URI follows this hostname.
- The BFF calls the gateway and Keycloak through the public edge, the same way a bank's own
  system would, with the client-credentials token the cell router expects. Its NetworkPolicy
  allows HTTPS out to public addresses only (private ranges are excluded). Within the cluster
  it may reach only Vault, the database on 5433, the OpenTelemetry collector, DNS and the
  bank's SIEM network. Inbound traffic comes only from the edge proxies, and metrics are read
  from the observability namespace.

## Decision
The options marked "chosen" above. `platform/charts/dashboard-bff/ci/check.sh` (run by
`scripts/infra.sh`) checks the following:

- the pods never get the migrate role or mode, and run with Flyway off and the bank's own app
  role;
- the Job runs PreSync in migration-only mode with the migrate role;
- the chart refuses to render without a valid tenant, a client or image digests;
- every bank renders.

`scripts/policies.sh test` runs the rendered chart through the admission policies.

## Consequences
- A bank's dashboard goes live by adding `dashboard.client_id` to its tenant file, creating the
  per-bank Vault roles and keys (`configure.sh`, ADR-0031), its Keycloak realm and its KV
  secrets (OIDC client, gateway client, Keycloak admin client, SIEM CA), then running
  `actor-keys`.
- Any new script, style or font origin needs a change to `security-headers.json`. The browser
  tests fail until it is made, which is the point. Inline scripts and styles are not allowed.
- The image build now needs Node for the pages stage. The root `.dockerignore` keeps
  `node_modules`, build output and Terraform state out of the build context.
- A migration that fails stops the sync before any pod changes. A migration must still work
  with the previous release's pods for the length of a rolling update.
