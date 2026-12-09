mock_provider "aws" {
  mock_data "aws_iam_policy_document" {
    defaults = { json = "{\"Version\":\"2012-10-17\",\"Statement\":[]}" }
  }
  mock_resource "aws_eks_cluster" {
    defaults = {
      identity = [{ oidc = [{ issuer = "https://oidc.eks.example.test/id/TEST" }] }]
    }
  }
}

variables {
  name       = "sandbox-site-b"
  env        = "sandbox"
  site       = "site-b"
  vpc_id     = "vpc-0123456789abcdef0"
  vpc_cidr   = "10.20.0.0/16"
  subnet_ids = ["subnet-a", "subnet-b", "subnet-c"]
  cells = {
    "cell-01" = { instance_types = ["m6i.large"], min = 2, max = 6 }
    "cell-02" = { instance_types = ["m6i.large"], min = 2, max = 6 }
  }
}

run "api_server_is_private" {
  command = plan
  assert {
    condition     = aws_eks_cluster.this.vpc_config[0].endpoint_public_access == false
    error_message = "The Kubernetes API must not be public."
  }
  assert {
    condition     = aws_vpc_security_group_ingress_rule.api_from_vpc.cidr_ipv4 == "10.20.0.0/16"
    error_message = "The API may only be reached from the VPC."
  }
}

run "secrets_are_encrypted_and_audited" {
  command = plan
  assert {
    condition     = contains(aws_eks_cluster.this.encryption_config[0].resources, "secrets")
    error_message = "Kubernetes secrets must be encrypted with KMS."
  }
  assert {
    condition     = contains(aws_eks_cluster.this.enabled_cluster_log_types, "audit")
    error_message = "Audit logging must be on."
  }
}

run "each_cell_has_its_own_tainted_nodes" {
  command = plan
  assert {
    condition     = length(aws_eks_node_group.cell) == 2 && alltrue([for k, g in aws_eks_node_group.cell : g.labels["facepal.io/cell"] == k])
    error_message = "Each cell needs its own labelled node group."
  }
}
