include "root" {
  path = find_in_parent_folders("root.hcl")
}

terraform {
  source = "${get_repo_root()}/infra/modules/storage"
}

inputs = {
  buckets = {
    evidence       = { object_lock = true, retention_days = 30 } # sandbox: short retention
    reconciliation = { object_lock = false, retention_days = 0 }
    backups        = { object_lock = false, retention_days = 0 }
  }
}
