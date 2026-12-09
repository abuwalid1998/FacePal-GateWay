mock_provider "aws" {
  mock_data "aws_iam_policy_document" {
    defaults = { json = "{\"Version\":\"2012-10-17\",\"Statement\":[]}" }
  }
  mock_resource "aws_s3_bucket" {
    defaults = { arn = "arn:aws:s3:::facepal-test" }
  }
}

variables {
  env  = "sandbox"
  site = "site-b"
}

run "no_bucket_can_be_public" {
  command = plan
  assert {
    condition = alltrue([for b in aws_s3_bucket_public_access_block.this :
    b.block_public_acls && b.block_public_policy && b.ignore_public_acls && b.restrict_public_buckets])
    error_message = "Every bucket must block public access."
  }
  assert {
    condition     = length(aws_s3_bucket_public_access_block.this) == length(aws_s3_bucket.this)
    error_message = "A bucket is missing its public access block."
  }
}

run "everything_is_encrypted_and_versioned" {
  command = plan
  assert {
    condition = alltrue([for e in aws_s3_bucket_server_side_encryption_configuration.this :
    one(e.rule).apply_server_side_encryption_by_default[0].sse_algorithm == "aws:kms"])
    error_message = "Buckets must use KMS encryption."
  }
  assert {
    condition     = alltrue([for v in aws_s3_bucket_versioning.this : v.versioning_configuration[0].status == "Enabled"])
    error_message = "Buckets must be versioned."
  }
}

run "evidence_is_write_once" {
  command = plan
  assert {
    condition     = aws_s3_bucket_object_lock_configuration.this["evidence"].rule[0].default_retention[0].mode == "COMPLIANCE"
    error_message = "Evidence must be under compliance-mode Object Lock."
  }
}
