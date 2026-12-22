output "vpc_id" { value = aws_vpc.this.id }
output "public_subnets" { value = aws_subnet.public[*].id }
output "data_subnets" { value = aws_subnet.data[*].id }
output "alb_group" { value = aws_security_group.alb.id }
output "tasks_group" { value = aws_security_group.tasks.id }
output "data_group" { value = aws_security_group.data.id }
