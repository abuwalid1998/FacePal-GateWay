variable "name" {
  type        = string
  description = "Cluster name, for example sandbox-site-b."
}

variable "env" {
  type        = string
  description = "Environment."
}

variable "site" {
  type        = string
  description = "Site name."
}

variable "kubernetes_version" {
  type        = string
  description = "Kubernetes minor version."
  default     = "1.31"
}

variable "vpc_id" {
  type        = string
  description = "VPC from the network module."
}

variable "vpc_cidr" {
  type        = string
  description = "VPC range; the only source allowed to reach the API server."
}

variable "subnet_ids" {
  type        = list(string)
  description = "Private app subnets."
}

variable "cells" {
  type = map(object({
    instance_types = list(string)
    min            = number
    max            = number
  }))
  description = "Node group per cell."
  default = {
    "cell-01" = { instance_types = ["m6i.large"], min = 2, max = 6 }
  }
}

variable "shared" {
  type = map(object({
    instance_types = list(string)
    min            = number
    max            = number
    tainted        = bool
  }))
  description = "Node groups outside the cells: one untainted `system` group, and tainted ones such as `data`."
  default = {
    system = { instance_types = ["m6i.large"], min = 2, max = 4, tainted = false }
    data   = { instance_types = ["r6i.xlarge"], min = 3, max = 3, tainted = true }
  }

  validation {
    condition     = length([for g in values(var.shared) : g if !g.tainted]) == 1 && try(!var.shared["system"].tainted, false)
    error_message = "Exactly one shared group is untainted, and it is `system`."
  }
}

variable "oidc_thumbprints" {
  type        = list(string)
  description = "Thumbprints for the cluster OIDC issuer (used by workload IAM roles)."
  default     = []
}

variable "tags" {
  type        = map(string)
  description = "Extra tags."
  default     = {}
}
