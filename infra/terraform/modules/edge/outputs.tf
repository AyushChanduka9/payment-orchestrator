output "host" { value = local.own_domain ? var.domain_name : lower(aws_lb.this.dns_name) }
output "target_groups" { value = { for k, g in aws_lb_target_group.this : k => g.arn } }
output "alb_suffix" { value = aws_lb.this.arn_suffix }
output "target_group_suffixes" { value = { for k, g in aws_lb_target_group.this : k => g.arn_suffix } }
