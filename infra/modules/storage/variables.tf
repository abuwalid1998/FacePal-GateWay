variable "name_prefix" {
  type        = string
  description = "Globally unique prefix for bucket names."
  default     = "facepal"
}

variable "env" {
  type        = string
  description = "Environment."
}

variable "site" {
  type        = string
  description = "Site name."
}

variable "buckets" {
  type = map(object({
    object_lock    = bool
    retention_days = number
  }))
  description = "Buckets by purpose."
  default = {
    evidence       = { object_lock = true, retention_days = 3650 }
    reconciliation = { object_lock = false, retention_days = 0 }
    backups        = { object_lock = false, retention_days = 0 }
  }
}

variable "tags" {
  type        = map(string)
  description = "Extra tags."
  default     = {}
}
