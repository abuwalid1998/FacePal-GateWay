# Production (stage Y). Applied by a person only: scripts/env.sh refuses without a terminal and
# Terragrunt asks before each stack (docs/golive/checklist.md). Never by CI or an agent.
locals {
  env = "production"
}
