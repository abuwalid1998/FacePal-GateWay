# services/gateway-api (red zone: every file, the security lead signs off)

gateway-v1 inside each cell (stage U, ADR-0026): the bank dashboard's API. The cell router sends
every gateway-v1 operation here except `streamEvents` (notifications). For each call it:

1. takes the operation from `X-FacePal-Operation` and the bank from `X-FacePal-Tenant` (both set
   by the cell router); a bank of another cell gets 421 WRONG_CELL;
2. refuses any caller but the bank's dashboard OAuth client (`dashboard.client_id` in
   `tenants/<id>.yaml`): NOT_THE_DASHBOARD_CLIENT. One exception: `operations.reports_client_id`,
   FacePal's pilot reports client, for the exact GET paths in `pilotReads` (ADR-0087);
3. for an action, verifies `X-FacePal-Actor` and, where gateway-v1 asks for one,
   `X-FacePal-Checker` with `libs/go/actor` against the bank's `dashboard.actor_keys`, then
   checks the signed `base` role against `operations.json` (makers and checkers);
4. forwards to the owner in `upstreams.yaml` with the verified identities as
   `X-FacePal-Actor-Sub|Role|Base` and `X-FacePal-Checker-Sub|Role|Base`. Signed headers and
   `Authorization` never travel further; identity headers that arrive are deleted first.
   An operation with no owner yet answers 501 OPERATION_NOT_AVAILABLE after verification.
   An operation whose contract header is `CheckerOptional` and that has actions with and without
   a checker (`updateFraudCase`) is `checker_optional`: a checker that is sent is checked, none
   is forwarded as none, and the owner must refuse what needs one (ADR-0042).

Files: `operations.go` (builds and loads `operations.json`), `gateway.go` (the checks and the
proxy), `upstreams.yaml`, `main.go` (environment, replay store, health).

- `operations.json` is generated from `contracts/openapi/gateway-v1.yaml` and
  `services/dashboard-bff/policy/data.json`. After changing either:
  `go test ./services/gateway-api -run TestOperationsAreCurrent -update`.
- Add an owner to `upstreams.yaml` only once its service serves the operation (under
  `/internal/gateway` + the gateway-v1 path), and add that service to `allowEgressToServices`
  in `deploy/values.yaml` in the same change.
- An owner may name `paths`: exact gateway-v1 paths of the operation another service answers
  (`getReportData`: RP-21 to RP-24 from the reconciliation service, ADR-0039; the face and
  fraud reports from the risk engine, ADR-0050). Exact only; any other path stays with the
  operation's owner. The checks before forwarding never change.
- Every refusal is a problem code from the gateway; the replay store failing is 503, never a pass.
- Log codes and trace IDs only: never the signed headers, user IDs, bodies or tokens.

Commands: `go test ./services/gateway-api ./libs/go/actor`. Database `gateway_api` (table
`actor_replay`), created by `platform/local/ysql/init.sql` locally and by Vault's database role
`gateway-api` in a cell.
