variable "name" { type = string }
variable "subnets" { type = list(string) }
variable "security_group" { type = string }
variable "db_instance_class" { type = string }
variable "redis_node_type" { type = string }
variable "keep_data" {
  description = "true for a real environment: standby database, a week of backups, protection from deletion."
  type        = bool
}
