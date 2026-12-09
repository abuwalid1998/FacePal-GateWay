# Shared Terragrunt settings for every environment and site. State is per stack, encrypted,
# with a lock table; the state bucket itself is created once per account by hand (see README).
locals {
  env_vars  = read_terragrunt_config(find_in_parent_folders("env.hcl"))
  site_vars = read_terragrunt_config(find_in_parent_folders("site.hcl"))
  env       = local.env_vars.locals.env
  site      = local.site_vars.locals.site
  region    = local.site_vars.locals.region
}

remote_state {
  backend = "s3"
  generate = {
    path      = "backend.tf"
    if_exists = "overwrite_terragrunt"
  }
  config = {
    bucket         = "facepal-tfstate-${local.env}-${local.site}"
    key            = "${path_relative_to_include()}/terraform.tfstate"
    region         = local.region
    encrypt        = true
    dynamodb_table = "facepal-tflock-${local.env}-${local.site}"
  }
}

generate "provider" {
  path      = "provider.tf"
  if_exists = "overwrite_terragrunt"
  contents  = <<-EOT
    provider "aws" {
      region = "${local.region}"
      default_tags {
        tags = {
          "facepal.io/env"        = "${local.env}"
          "facepal.io/site"       = "${local.site}"
          "facepal.io/managed-by" = "terraform"
        }
      }
    }
  EOT
}

inputs = {
  env  = local.env
  site = local.site
}
