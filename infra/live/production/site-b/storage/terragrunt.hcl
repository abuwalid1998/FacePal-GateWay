include "root" {
  path = find_in_parent_folders("root.hcl")
}

terraform {
  source = "${get_repo_root()}/infra/modules/storage"
}

inputs = {
  buckets = {
    # Evidence is write-once for the retention the PMA sets. TODO(legal-counsel): confirm the
    # period; ten years is assumed until then (records kept longest by payment regulations).
    evidence       = { object_lock = true, retention_days = 3650 }
    reconciliation = { object_lock = true, retention_days = 3650 }
    backups        = { object_lock = false, retention_days = 0 }
  }
}
