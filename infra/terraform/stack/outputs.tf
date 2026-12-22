output "url" {
  description = "The dashboard. The merchant API is under /v1/payments of the same address."
  value       = "https://${module.edge.host}"
}

output "secret_id" {
  description = "Dashboard password and merchant key: aws secretsmanager get-secret-value --secret-id ..."
  value       = aws_secretsmanager_secret.app.id
}

# What the smoke test needs to start a one-off task inside the network (scripts/cloud.sh).
output "smoke" {
  value = {
    cluster         = aws_ecs_cluster.this.name
    task_definition = module.simulator.task_definition
    log_group       = module.simulator.log_group
    subnets         = module.network.public_subnets
    security_group  = module.network.tasks_group
    api             = local.api
    worker          = local.worker
    simulator       = local.simulator
  }
}
