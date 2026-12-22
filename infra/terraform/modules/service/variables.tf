variable "prefix" { type = string }
variable "name" { type = string }
variable "image" { type = string }
variable "port" { type = number }
variable "cpu" { type = number }
variable "memory" { type = number }
variable "health_command" { type = string }

variable "start_seconds" {
  description = "How long it may take to start before a failed health check counts."
  type        = number
  default     = 30
}

variable "environment" {
  type    = map(string)
  default = {}
}

variable "secrets" {
  description = "Environment variable name to what ECS should fetch from Secrets Manager."
  type        = map(string)
  default     = {}
}

variable "secret_arns" {
  description = "The secrets that this service's start role may read."
  type        = list(string)
  default     = []
}

variable "policies" {
  description = "IAM policies (JSON) for the running code. A list, because Terraform must know how many there are before it knows what is in them."
  type        = list(string)
  default     = []
}

variable "migrate" {
  description = "Run the database migration first, in its own container. Flyway takes a lock, so several tasks may start at once."
  type        = object({ image = string, environment = map(string), secrets = map(string) })
  default     = null
}

variable "min_tasks" {
  type    = number
  default = 1
}

variable "max_tasks" {
  type    = number
  default = 1
}

variable "scale_on_queue" {
  description = "Name of the SQS queue whose length also adds tasks."
  type        = string
  default     = null
}

variable "single" {
  description = "Never run two at once, not even during a deploy."
  type        = bool
  default     = false
}

variable "spot" {
  description = "Cheaper, but AWS may stop a task with two minutes' notice."
  type        = bool
}

variable "cluster_arn" { type = string }
variable "cluster_name" { type = string }
variable "namespace_id" { type = string }
variable "subnets" { type = list(string) }
variable "security_group" { type = string }

variable "target_group_arn" {
  type    = string
  default = null
}
