include "root" {
  path = find_in_parent_folders("root.hcl")
}

terraform {
  source = "${get_repo_root()}/infra/modules/hsm-link"
}

dependency "network" {
  config_path  = "../network"
  mock_outputs = { data_subnet_ids = ["subnet-mock-a", "subnet-mock-b"] }
}

dependency "k8s" {
  config_path  = "../k8s"
  mock_outputs = { cluster_security_group_id = "sg-mock" }
}

inputs = {
  subnet_ids               = dependency.network.outputs.data_subnet_ids
  client_security_group_id = dependency.k8s.outputs.cluster_security_group_id
  hsm_count                = 2 # two zones: one HSM lost keeps signing
}
