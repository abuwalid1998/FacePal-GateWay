# HSM link for Site B: a CloudHSM cluster in the data subnets. Only the Kubernetes nodes may open
# the HSM client ports; nothing else in the VPC, and nothing outside it. Key ceremonies happen
# by hand with two officers (docs/design/techstack.md); this module never creates keys.
locals {
  tags = merge(var.tags, { "facepal.io/env" = var.env, "facepal.io/site" = var.site })
}

resource "aws_cloudhsm_v2_cluster" "this" {
  hsm_type   = var.hsm_type
  subnet_ids = var.subnet_ids
  tags       = merge(local.tags, { Name = "${var.env}-${var.site}-hsm" })
}

resource "aws_cloudhsm_v2_hsm" "this" {
  count      = var.hsm_count
  cluster_id = aws_cloudhsm_v2_cluster.this.cluster_id
  subnet_id  = var.subnet_ids[count.index % length(var.subnet_ids)]
}

# The cluster's own security group is created by AWS; we add the only allowed source.
resource "aws_vpc_security_group_ingress_rule" "clients" {
  security_group_id            = aws_cloudhsm_v2_cluster.this.security_group_id
  description                  = "HSM client ports from Kubernetes nodes only"
  referenced_security_group_id = var.client_security_group_id
  from_port                    = 2223
  to_port                      = 2225
  ip_protocol                  = "tcp"
}
