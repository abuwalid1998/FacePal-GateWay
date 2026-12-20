include "root" {
  path = find_in_parent_folders("root.hcl")
}

terraform {
  source = "${get_repo_root()}/infra/modules/network"
}

inputs = {
  cidr         = "10.30.0.0/16"
  az_count     = 3
  nat_gateways = 3 # one per zone: losing a zone does not cut the others' egress
}
