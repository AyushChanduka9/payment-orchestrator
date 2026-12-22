variable "region" {
  type    = string
  default = "ap-south-1"
}

variable "registry" {
  description = "Where the images are: <account>.dkr.ecr.<region>.amazonaws.com"
  type        = string
}

variable "image_tag" {
  description = "The commit to run."
  type        = string
  validation {
    condition     = can(regex("^[0-9a-f]{7,40}$", var.image_tag))
    error_message = "Use a commit hash. A moving tag such as latest would make it unclear what runs."
  }
}

variable "allowed_cidrs" {
  description = "Addresses that may reach the load balancer, e.g. [\"203.0.113.7/32\"]."
  type        = list(string)
  validation {
    condition     = length(var.allowed_cidrs) > 0 && alltrue([for c in var.allowed_cidrs : can(cidrhost(c, 0))])
    error_message = "Give at least one address range, such as 203.0.113.7/32."
  }
  validation {
    condition     = var.domain_name != "" || alltrue([for c in var.allowed_cidrs : !endswith(c, "/0")])
    error_message = "Opening it to everyone needs your own domain with a real certificate (domain_name)."
  }
}

variable "domain_name" {
  description = "e.g. pay.example.com. Empty: the load balancer's own name and a self-signed certificate."
  type        = string
  default     = ""
}

variable "zone_name" {
  description = "The Route 53 zone domain_name lies in, e.g. example.com."
  type        = string
  default     = ""
}

variable "alert_email" {
  description = "Gets the alarms. AWS first sends a confirmation link."
  type        = string
}

variable "merchant_webhook_url" {
  description = "Where the demo merchant wants to be told about its payments (https). Empty: nowhere."
  type        = string
  default     = ""
}

variable "keep_data" {
  description = "false: a demo that can be destroyed with one command. true: standby database, backups, deletion protection."
  type        = bool
  default     = false
}

variable "secrets_version" {
  description = "Raise by one to replace every generated secret."
  type        = number
  default     = 1
}

variable "db_instance_class" {
  type    = string
  default = "db.t4g.small"
}

variable "redis_node_type" {
  type    = string
  default = "cache.t4g.micro"
}

variable "api_size" {
  type    = object({ cpu = number, memory = number, min = number, max = number })
  default = { cpu = 1024, memory = 2048, min = 2, max = 4 }
}

variable "worker_size" {
  type    = object({ cpu = number, memory = number, min = number, max = number })
  default = { cpu = 512, memory = 1024, min = 1, max = 3 }
}
