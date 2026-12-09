mock_provider "aws" {
  mock_resource "aws_cloudhsm_v2_cluster" {
    defaults = { security_group_id = "sg-0hsm0000000000000", cluster_id = "cluster-test" }
  }
}

variables {
  env                      = "sandbox"
  site                     = "site-b"
  subnet_ids               = ["subnet-data-a", "subnet-data-b"]
  client_security_group_id = "sg-0nodes00000000000"
}

run "only_cluster_nodes_reach_the_hsm" {
  command = plan
  assert {
    condition     = aws_vpc_security_group_ingress_rule.clients.referenced_security_group_id == "sg-0nodes00000000000"
    error_message = "The HSM must only accept the node security group."
  }
  assert {
    condition     = aws_vpc_security_group_ingress_rule.clients.cidr_ipv4 == null
    error_message = "The HSM must not accept an address range."
  }
}

run "production_needs_two_hsms" {
  command = plan
  variables {
    hsm_count = 2
  }
  assert {
    condition     = aws_cloudhsm_v2_hsm.this[0].subnet_id != aws_cloudhsm_v2_hsm.this[1].subnet_id
    error_message = "HSMs must be spread across zones."
  }
}
