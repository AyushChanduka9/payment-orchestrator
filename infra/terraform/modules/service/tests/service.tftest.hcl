mock_provider "aws" {
  mock_data "aws_iam_policy_document" { defaults = { json = "{\"Version\":\"2012-10-17\",\"Statement\":[]}" } }
  mock_data "aws_region" { defaults = { region = "ap-south-1" } }
  mock_resource "aws_iam_role" { defaults = { arn = "arn:aws:iam::123456789012:role/payorch-task-x" } }
  mock_resource "aws_ecs_task_definition" { defaults = { arn = "arn:aws:ecs:ap-south-1:123456789012:task-definition/x:1" } }
  mock_resource "aws_service_discovery_service" { defaults = { arn = "arn:aws:servicediscovery:ap-south-1:123456789012:service/srv-1" } }
}

variables {
  prefix         = "payorch"
  name           = "api"
  image          = "registry/api:1"
  port           = 8080
  cpu            = 256
  memory         = 512
  health_command = "true"
  spot           = false
  cluster_arn    = "arn:aws:ecs:ap-south-1:123456789012:cluster/payorch"
  cluster_name   = "payorch"
  namespace_id   = "ns-1"
  subnets        = ["subnet-1"]
  security_group = "sg-1"
}

run "a_service_with_a_migration_waits_for_it_and_never_sees_the_owner_password" {
  variables {
    secrets = { DB_PASSWORD = "app" }
    migrate = { image = "registry/migrate:1", environment = {}, secrets = { FLYWAY_PASSWORD = "owner" } }
  }
  assert {
    condition     = jsondecode(aws_ecs_task_definition.this.container_definitions)[1].dependsOn == [{ containerName = "migrate", condition = "SUCCESS" }]
    error_message = "The service must not start on an old schema."
  }
  assert {
    condition     = !strcontains(jsonencode(jsondecode(aws_ecs_task_definition.this.container_definitions)[1]), "owner")
    error_message = "Only the migration may use the owner's password."
  }
}

run "a_failed_deploy_rolls_back_and_old_tasks_stay_until_new_ones_are_healthy" {
  assert {
    condition     = aws_ecs_service.this.deployment_circuit_breaker[0].rollback && aws_ecs_service.this.deployment_minimum_healthy_percent == 100
    error_message = "A bad version must not take the service down."
  }
}

run "a_service_with_its_state_in_memory_never_runs_twice" {
  variables { single = true }
  assert {
    condition     = aws_ecs_service.this.deployment_maximum_percent == 100
    error_message = "Two simulators would each know half of the truth."
  }
}

run "code_that_needs_nothing_from_aws_gets_nothing" {
  assert {
    condition     = length(aws_iam_role_policy.run) == 0
    error_message = "No permissions by default."
  }
}
