resource "aws_db_subnet_group" "this" {
  name       = var.name
  subnet_ids = var.subnets
}

resource "aws_db_parameter_group" "this" {
  name   = "${var.name}-pg16"
  family = "postgres16"
  parameter {
    name  = "rds.force_ssl" # refuse unencrypted connections, even inside our network
    value = "1"
  }
}

resource "aws_db_instance" "this" {
  identifier            = var.name
  engine                = "postgres"
  engine_version        = "16"
  instance_class        = var.db_instance_class
  allocated_storage     = 20
  max_allocated_storage = 50
  storage_type          = "gp3"
  storage_encrypted     = true
  db_name               = "payorch"
  username              = "payorch"
  # RDS makes up the owner's password and keeps it in Secrets Manager; it is never in our state. Only
  # the migration reads it. The services have their own, weaker user.
  manage_master_user_password = true

  db_subnet_group_name         = aws_db_subnet_group.this.name
  parameter_group_name         = aws_db_parameter_group.this.name
  vpc_security_group_ids       = [var.security_group]
  publicly_accessible          = false
  multi_az                     = var.keep_data # a standby in the other zone doubles the price
  backup_retention_period      = var.keep_data ? 7 : 1
  deletion_protection          = var.keep_data
  skip_final_snapshot          = !var.keep_data
  final_snapshot_identifier    = var.keep_data ? "${var.name}-final" : null
  auto_minor_version_upgrade   = true
  copy_tags_to_snapshot        = true
  performance_insights_enabled = false
  apply_immediately            = !var.keep_data
}

# Only an accelerator: if it is lost, routing falls back to defaults and no money state is gone
# (D-045). So one small node without a password, reachable by our tasks only.
resource "aws_elasticache_subnet_group" "this" {
  name       = var.name
  subnet_ids = var.subnets
}

resource "aws_elasticache_replication_group" "this" {
  replication_group_id       = var.name
  description                = "Routing statistics and circuit breakers"
  engine                     = "redis"
  engine_version             = "7.1"
  node_type                  = var.redis_node_type
  num_cache_clusters         = 1
  automatic_failover_enabled = false
  subnet_group_name          = aws_elasticache_subnet_group.this.name
  security_group_ids         = [var.security_group]
  at_rest_encryption_enabled = true
}
