output "vpc_id" {
  value = aws_vpc.this.id
}

output "edge_subnet_ids" {
  value = aws_subnet.edge[*].id
}

output "app_subnet_ids" {
  value = aws_subnet.app[*].id
}

output "data_subnet_ids" {
  value = aws_subnet.data[*].id
}
