mock_provider "aws" {
  mock_data "aws_iam_policy_document" {
    defaults = { json = "{\"Version\":\"2012-10-17\",\"Statement\":[]}" }
  }
  mock_resource "aws_iam_openid_connect_provider" {
    defaults = { arn = "arn:aws:iam::111111111111:oidc-provider/oidc.eks.example.test/id/TEST" }
  }
  mock_resource "aws_iam_role" {
    defaults = { arn = "arn:aws:iam::111111111111:role/mock" }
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

run "add_ons_have_an_untainted_group_and_the_data_services_their_own" {
  command = plan
  assert {
    condition     = length(aws_eks_node_group.shared["system"].taint) == 0 && length(aws_eks_node_group.cell["cell-01"].taint) == 1
    error_message = "Only the system group may be without a taint."
  }
  assert {
    condition     = one(aws_eks_node_group.shared["data"].taint).value == "data" && aws_eks_node_group.shared["data"].labels["facepal.io/pool"] == "data"
    error_message = "The database, Kafka and Redis need their own tainted, labelled nodes."
  }
}

run "a_second_untainted_group_is_refused" {
  command = plan
  variables {
    shared = {
      system = { instance_types = ["m6i.large"], min = 2, max = 4, tainted = false }
      extra  = { instance_types = ["m6i.large"], min = 1, max = 1, tainted = false }
    }
  }
  expect_failures = [var.shared]
}

run "network_policies_are_enforced_and_volumes_have_a_driver" {
  command = plan
  assert {
    condition     = jsondecode(aws_eks_addon.vpc_cni.configuration_values).enableNetworkPolicy == "true"
    error_message = "Without this the default-deny policies do nothing."
  }
  assert {
    condition     = aws_eks_addon.ebs_csi.addon_name == "aws-ebs-csi-driver" && aws_iam_role_policy_attachment.ebs_csi.role != aws_iam_role.node.name
    error_message = "The volume driver needs its own role."
  }
}
