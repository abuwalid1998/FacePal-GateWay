include "root" {
  path = find_in_parent_folders("root.hcl")
}

terraform {
  source = "${get_repo_root()}/infra/modules/network"
}

inputs = {
  cidr         = "10.20.0.0/16"
  az_count     = 3
  nat_gateways = 1
}
