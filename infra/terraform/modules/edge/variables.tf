variable "name" { type = string }
variable "vpc_id" { type = string }
variable "subnets" { type = list(string) }
variable "security_group" { type = string }
variable "domain_name" { type = string }
variable "zone_name" { type = string }
variable "keep_data" { type = bool }
