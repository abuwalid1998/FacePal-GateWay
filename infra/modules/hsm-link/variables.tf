variable "env" {
  type        = string
  description = "Environment."
}

variable "site" {
  type        = string
  description = "Site name."
}

variable "subnet_ids" {
  type        = list(string)
  description = "Data subnets (no internet route)."
}

variable "client_security_group_id" {
  type        = string
  description = "Security group of the Kubernetes nodes; the only allowed HSM client."
}

variable "hsm_type" {
  type        = string
  description = "CloudHSM instance type."
  default     = "hsm1.medium"
}

variable "hsm_count" {
  type        = number
  description = "HSMs in the cluster; two or more outside sandbox."
  default     = 1
  validation {
    condition     = var.hsm_count >= 1
    error_message = "At least one HSM."
  }
}

variable "tags" {
  type        = map(string)
  description = "Extra tags."
  default     = {}
}
