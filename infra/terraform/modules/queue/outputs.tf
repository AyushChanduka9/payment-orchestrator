output "url" { value = aws_sqs_queue.this.id }
output "arn" { value = aws_sqs_queue.this.arn }
output "name" { value = aws_sqs_queue.this.name }
output "dead_name" { value = aws_sqs_queue.dead.name }
