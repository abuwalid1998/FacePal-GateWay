variable "env" {
  type        = string
  description = "Environment."
}

variable "repositories" {
  type        = list(string)
  description = "Image repositories, one per service and simulator."
}

variable "pull_principal_arns" {
  type        = list(string)
  description = "Roles allowed to pull, normally the cluster node role."
}

variable "push_principal_arns" {
  type        = list(string)
  description = "Roles allowed to push, normally the CI role (GitHub OIDC)."
  default     = []
}

variable "tags" {
  type        = map(string)
  description = "Extra tags."
  default     = {}
}
