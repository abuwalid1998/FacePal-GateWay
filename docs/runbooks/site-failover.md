# Runbook: site failover (stage W, W.3)

Target (design 4.12): no payment lost (RPO 0) and payments again within 5 minutes (RTO).
Practised every quarter in pre-production (techstack, "Tests that prove recovery"), and before
launch as stage W's drill. Owner: platform and reliability on-call.

## How the design survives a lost site

- **Database.** YugabyteDB keeps three copies of every tablet: Site A, Site B and the tie-breaker
  (techstack, data stores). A commit needs two of three, so losing one site loses no committed
  write, and the surviving copies elect new tablet leaders by themselves within seconds. Nothing
  is promoted by hand.
- **Traffic.** Global DNS health checks send phones, terminals and bank connectors to the healthy
  site's edge; each site runs every cell (ADR-0004), so the cell router finds the same cell there.
- **State that may be lost.** Redis (live requests, idempotency keys, replay store) is rebuilt
  from the database; a request in flight at the moment of loss fails and the phone or POS retries
  with the same Idempotency-Key. Payments whose bank answer was in flight go UNKNOWN and are
  resolved by status inquiry (pacs.028), 99% within 60 s.

## Drill (pre-production)

1. Start the load from a generator outside both sites at the agreed rate (`tests/load/README.md`,
   "In staging"), with `DURATION` long enough to cover the drill (30 minutes).
2. Note the time, then cut Site B off: `platform/chaos/run.sh site` on Site B's cluster (all
   FacePal pods lose the network for 10 minutes), or for the full drill withdraw Site B's routes
   at the network edge. Do not touch Site A.
3. Watch Site A's Grafana: approvals per second, `max(facepal_payments_in_state{state="UNKNOWN"})`,
   `max(facepal_payments_oldest_unknown_seconds)`, YugabyteDB leader moves.
4. Recovered when approvals at Site A are back to the offered rate with at least 99.9% success
   (the site experiment's probe judges this at 5 minutes). Write the time down.
5. Bring Site B back. Tablets re-replicate; check `yb-admin list_all_tablet_servers` shows every
   server alive and no under-replicated tablets before ending the drill.
6. Stop the load and run the ledger check against each cell's engine database and the bank
   simulator (`go run ./tests/load/ledger check ...`). It must report no problems.
7. Keep the evidence: the chaos result, Grafana snapshots, the ledger JSON and the times, in
   `docs/evidence/W/failover-staging/`.

## Real incident

1. Confirm the site is lost, not one cell: the cell dashboards of every cell at that site are red.
2. If DNS has not moved traffic within 2 minutes, take the site out of the global DNS pool by hand.
3. Do not restart the surviving database or force leader moves: the tie-breaker keeps the quorum.
4. Watch UNKNOWN payments drain. Any still unknown after 10 minutes go to the exceptions queue
   (EX-01) as designed; the bank operations team works them from the dashboard.
5. When the site is back, let it catch up before putting it back in the DNS pool.

## Local rehearsal

`tests/load/run-db-drills.sh` (failover part): a synchronous PostgreSQL standby, the primary
killed under load, the standby promoted and the database address moved to it, timed to the
first payment credited after, then the ledger check. It shows the services reconnect and lose
nothing; it does not show DNS or YugabyteDB leader moves, which only the drill above can.
