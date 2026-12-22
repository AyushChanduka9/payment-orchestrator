variable "name" { type = string }
variable "alert_email" { type = string }
variable "log_groups" {
  description = "Keys api and worker."
  type        = map(string)
}
variable "queue_name" { type = string }
variable "dead_queue_name" { type = string }
variable "alb_suffix" { type = string }
variable "api_target_suffix" { type = string }
variable "db_id" { type = string }
