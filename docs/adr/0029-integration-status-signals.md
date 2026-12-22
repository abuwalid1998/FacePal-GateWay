# ADR-0029: Integration status: who measures each connection, and when it turns red

Status: Accepted (stage U part 4)
Deciders: solution architect, integration engineering lead, product owner
Related: ADR-0026 (dashboard BFF and gateway-api), ADR-0019 (bank connector), BRD IN-01 to IN-03

## Context
The BRD's Integrations module puts every connection FacePal depends on on one status page
(IN-01, refreshed at least every 30 seconds), wants a stopped service red within 60 seconds
(IN-02), and wants a record of incidents (IN-03). Each state change to Degraded or Down also
appears on every user's health strip. gateway-v1 had `getIntegrationStatus`, with a state,
a last success and a p95 latency, but no owner, so the gateway answered 501. Nobody measured
anything yet.

What FacePal can observe without new systems:
- The transaction engine records every pacs.002 that comes back (SENT to CREDITED or REJECTED)
  and every payment stuck in SENT or UNKNOWN.
- The bank connector serves `/healthz` (connector-v1 `getHealth`). It runs in the bank's
  network, on a management listener the engine does not use for instructions.
- The BFF sees every call it makes to gateway-v1, so it knows whether the gateway answers.

## Options considered
1. Who measures:
   - (a) A new monitoring service that probes everything and owns the status.
   - (b) Each connection is measured where it is already seen: the engine measures iBURAQ
     (from the pacs.002 flow) and the bank connector (a heartbeat); the BFF measures the gateway
     (from its own calls).
   - (c) gateway-api adds the status of everything it proxies.
2. How the engine reaches the connector's health check:
   - (a) A signed "ping" instruction through the instruction API.
   - (b) An optional `connector.health_url` in the bank's tenant file. The bank exposes the
     connector's `/healthz` to FacePal through the same mTLS ingress it uses for instructions.
     With no URL, the connector is not monitored and the page says so.
3. When there are no payments at all, what iBURAQ's state is:
   - (a) Down, because no message succeeded within the window.
   - (b) Operational with no answers in the window. iBURAQ is Down only when FacePal expected
     an answer and none came.

## Decision
- **1(b).** No new service, and no status made up by a proxy. The engine computes the
  connector and iBURAQ states every 30 seconds into `integration_status`, one row per bank
  and service. It serves gateway-v1 `getIntegrationStatus` for the payer's bank under
  `/internal/gateway/v1`. The BFF adds a `gateway` entry measured from its own calls in the
  last 5 minutes. When the gateway does not answer at all, the BFF still answers, with the
  gateway Down and the other entries absent.
- **2(b).** A ping inside the signed instruction API would change what FacePal signs, a red
  zone change that needs security review, only to learn what `/healthz` already says.
  `CONNECTOR_HEALTH_URLS` overrides it per bank, like `CONNECTOR_URLS`. With `bank-mode: sim`,
  the bank simulator's `/healthz` (`transaction-engine.bank-health-url`) stands in for every bank.
- **3(b).** A quiet night is not an outage. A bank with no traffic and a healthy connector shows
  iBURAQ Operational with no answers in the window, and the page shows how many answers the
  figures are based on.

Rules (checked every 30 seconds; windows end now):

| Service   | Down                                                               | Degraded                                                                 |
|-----------|--------------------------------------------------------------------|--------------------------------------------------------------------------|
| connector | No successful heartbeat in the last 60 s (`NO_HEARTBEAT`)          | Over 5% of heartbeats failed (`HEARTBEAT_ERRORS`) or p95 over 1 s (`SLOW`), last 5 min |
| iburaq    | A payment sent 10 s to 5 min ago still waits in SENT or UNKNOWN and no pacs.002 came in the last 5 min (`NO_PACS002`) | p95 time to credit over 10 s (`SLOW`); over 5% rejected among at least 20 answers (`REJECT_RATE`), last 15 min; 3 or more payments in UNKNOWN (`UNKNOWN_STATUS`) |
| gateway   | Every BFF call in the last 60 s failed (`NO_ANSWER`)               | Over 5% of BFF calls failed (`ERRORS`) or p95 over 1 s (`SLOW`), last 5 min |

Card payments (`rail = card`) do not go over iBURAQ and are left out of its figures.

- **Incidents (IN-03).** Each time a service leaves Operational, an incident row opens with its
  state and start time. It closes when the service returns to Operational, and changes state
  when the service moves between Degraded and Down. At most one incident per bank and service
  is open at a time (a unique partial index), so engine replicas cannot open two. RP-30 reads
  this table (stage U part 4d).
- **Contract (additive).** `IntegrationStatus` gains `since` (when the state began),
  `checked_at`, `error_rate` (a decimal string from "0.0000" to "1.0000", never a float),
  `answers` (how many messages the figures cover), `unknown_count` (iBURAQ) and `state_reason`
  (the codes above). Nothing is removed.
- **Not measured yet.** iDplus, the iBURAQ reconciliation file, Buraq RTGS, the Financial
  Follow-Up Unit channel and the SDK have no owner in this stage. The page names them as not
  monitored and gives no state. Their owners are the FPID vault (iDplus), the reconciliation
  job and the trust engine (SDK signals), as their modules are built.
- Maintenance windows (IN-08, Should) and alerting to ENG and OPS by email come later. The
  Degraded or Down state shows on every user's health strip from this stage.

## Consequences
- The status page reflects real message flow, not a synthetic probe. A connector can answer
  `/healthz` while iBURAQ rejects everything, and the page shows both.
- One engine query per bank every 30 seconds over the last 15 minutes of transitions. New
  indexes keep it cheap: `payment_transitions (tenant_id, to_status, at)` and a partial index
  on UNKNOWN payments.
- Heartbeat rows older than 24 hours are deleted on each run. Incidents are kept (RP-30 and the
  audit want them).

## Changed on 2026-12-22
The connector served `/healthz` on its management port only, which no bank opens to FacePal, so
2(b) needed a route of the bank's own that no guide asked for. Since connector-v1 1.1.0 the
instruction port answers `GET /healthz` too, to FacePal's certificate only. `connector.health_url`
is then the instruction URL's host with `/healthz`. The end-to-end run checks it that way.
