output "db_host" { value = aws_db_instance.this.address }
output "db_id" { value = aws_db_instance.this.identifier }
output "db_owner_secret" { value = aws_db_instance.this.master_user_secret[0].secret_arn }
output "redis_host" { value = aws_elasticache_replication_group.this.primary_endpoint_address }
