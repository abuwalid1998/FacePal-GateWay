mock_provider "aws" {
  mock_data "aws_iam_policy_document" {
    defaults = { json = "{\"Version\":\"2012-10-17\",\"Statement\":[]}" }
  }
}

variables {
  env                 = "sandbox"
  repositories        = ["trust-engine", "transaction-engine"]
  pull_principal_arns = ["arn:aws:iam::111111111111:role/sandbox-site-b-node"]
}

run "tags_are_immutable_and_scanned" {
  command = plan
  assert {
    condition     = alltrue([for r in aws_ecr_repository.this : r.image_tag_mutability == "IMMUTABLE"])
    error_message = "Image tags must be immutable."
  }
  assert {
    condition     = alltrue([for r in aws_ecr_repository.this : r.image_scanning_configuration[0].scan_on_push])
    error_message = "Every push must be scanned."
  }
}

run "every_repository_has_a_policy" {
  command = plan
  assert {
    condition     = length(aws_ecr_repository_policy.this) == length(var.repositories)
    error_message = "Every repository needs an access policy."
  }
}
