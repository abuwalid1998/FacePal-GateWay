# Runbook: backup and restore (stage W, W.3)

The database survives a lost site by replication (`site-failover.md`). Backups are for the
other failures: a bad migration, a mistaken bulk change, data that must be seen as it was.
Practised every month in pre-production (techstack, "Tests that prove recovery").

## What is kept

- **Point-in-time restore.** A YugabyteDB snapshot schedule per database keeps every change for
  7 days, so a database can be restored to any second in that window.
- **Off-site backups.** A daily full backup of each cell's databases goes, encrypted, to the
  tie-breaker location's object storage (techstack, sites) and each site's backup bucket
  (`infra/modules/storage`), kept 35 days.
- **Keys.** Field-encrypted columns (account references, FPID vault fields) need Vault Transit
  keys; Vault's own snapshots are kept with the same schedule. A restored database without the
  keys of its time cannot decrypt those fields.

## Set-up (once per site)

After `platform/data/databases.sh` has made the databases, start a snapshot schedule for each: one
snapshot an hour, kept 7 days (both numbers in minutes). List them with `list_snapshot_schedules`.

```bash
kubectl -n data exec yb-master-0 -- /home/yugabyte/bin/yb-admin \
  -master_addresses yb-master-0.yb-masters.data:7100,yb-master-1.yb-masters.data:7100,yb-master-2.yb-masters.data:7100 \
  -certs_dir_name /opt/certs/yugabyte create_snapshot_schedule 60 10080 ysql.transaction_engine
```

The daily off-site copy is not automated yet (`docs/stages/skipped.md`, stage W item 8).

## Drill (pre-production, monthly)

1. Pick a time a few minutes ago, during load, and write it down.
2. Restore that cell's databases to that time into a new, empty universe (never over the live
   one): from the snapshot schedule for the last 7 days, or the daily backup for older times.
3. Time it, from the start of the restore to the copy answering queries.
4. Check the copy: every table readable; the engine's payment count lies between the live counts
   just before and after the chosen time; every payment in the copy exists live with the same
   amount and currency; every payment made before the chosen time is in the copy.
5. Decrypt a sample of account references in the copy with Vault to prove the keys line up.
6. Delete the copy. Keep the times and checks in `docs/evidence/W/restore-staging/`.

## Real restore

1. Stop writers to the damaged database first (scale the owning service to zero) so the restore
   point stays clean.
2. Restore to a new universe at the last good time; check it as in the drill.
3. Payments made after that time are not in the copy. Before switching, list them from the
   live database (or the event log) and from the bank connectors' records, and replay or
   reconcile each; never switch while one is unaccounted for.
4. Point the service at the copy (its database credentials in Vault), scale it back up, and run
   the reconciliation for the day.

## Local rehearsal

`tests/load/run-db-drills.sh` (restore part): a PostgreSQL base backup, then under load a named
restore point; the backup and the archived WAL are restored to it on another port, timed, and
checked as in step 4.
