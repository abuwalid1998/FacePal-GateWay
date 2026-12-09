mock_provider "aws" {
  mock_data "aws_availability_zones" {
    defaults = { names = ["eu-central-1a", "eu-central-1b", "eu-central-1c"] }
  }
}

variables {
  env  = "sandbox"
  site = "site-b"
}

run "no_subnet_hands_out_public_addresses" {
  command = apply
  assert {
    condition     = alltrue([for s in aws_subnet.edge : s.map_public_ip_on_launch == false])
    error_message = "Edge subnets must not give public IPs to instances."
  }
}

run "only_edge_routes_to_the_internet_gateway" {
  command = apply
  assert {
    condition     = length(aws_route_table.data.route) == 0
    error_message = "Data subnets must have no route out."
  }
  assert {
    condition     = alltrue([for rt in aws_route_table.app : alltrue([for r in rt.route : r.gateway_id == null || r.gateway_id == ""])])
    error_message = "App subnets must leave through NAT, not the internet gateway."
  }
}

run "tiers_do_not_overlap" {
  command = apply
  assert {
    condition     = length(distinct(concat(aws_subnet.edge[*].cidr_block, aws_subnet.app[*].cidr_block, aws_subnet.data[*].cidr_block))) == 9
    error_message = "Subnet ranges overlap."
  }
}
