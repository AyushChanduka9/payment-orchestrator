variable "region" {
  description = "AWS region for everything."
  type        = string
  default     = "ap-south-1" # Mumbai
}

variable "github_repository" {
  description = "owner/name of the GitHub repository that may deploy. Empty: no GitHub access is created."
  type        = string
  default     = ""
  validation {
    condition     = var.github_repository == "" || can(regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$", var.github_repository))
    error_message = "Use the form owner/name, without wildcards: a wildcard would let other repositories in."
  }
}

variable "alert_email" {
  description = "Who hears about cost."
  type        = string
}

variable "monthly_budget_usd" {
  description = "Warn at half of this, at all of it, and when AWS expects to pass it. For the whole account."
  type        = number
  default     = 20
}
