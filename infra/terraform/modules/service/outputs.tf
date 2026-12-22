output "log_group" { value = aws_cloudwatch_log_group.this.name }
output "task_definition" { value = aws_ecs_task_definition.this.arn }
