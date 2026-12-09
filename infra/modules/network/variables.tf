variable "env" {
  type        = string
  description = "Environment: sandbox, preprod or prod."
}

variable "site" {
  type        = string
  description = "Site name, for example site-b."
}

variable "cidr" {
  type        = string
  description = "VPC range; a /16 is expected."
  default     = "10.20.0.0/16"
}

variable "az_count" {
  type        = number
  description = "Availability zones to spread over."
  default     = 3
  validation {
    condition     = var.az_count >= 2 && var.az_count <= 3
    error_message = "Use two or three availability zones."
  }
}

variable "nat_gateways" {
  type        = number
  description = "NAT gateways; one is enough for sandbox, one per zone in production."
  default     = 1
}

variable "flow_log_bucket_arn" {
  type        = string
  description = "S3 bucket for VPC flow logs; null turns flow logs off."
  default     = null
}

variable "tags" {
  type        = map(string)
  description = "Extra tags."
  default     = {}
}
