# Runs without an AWS account: the providers are mocked, our own logic is real.

mock_provider "aws" {
  mock_data "aws_iam_policy_document" { defaults = { json = "{\"Version\":\"2012-10-17\",\"Statement\":[]}" } }
  mock_data "aws_availability_zones" { defaults = { names = ["ap-south-1a", "ap-south-1b", "ap-south-1c"] } }
  mock_data "aws_region" { defaults = { region = "ap-south-1" } }
  mock_resource "aws_iam_role" { defaults = { arn = "arn:aws:iam::123456789012:role/payorch-task-x" } }
  mock_resource "aws_lb" { defaults = { arn = "arn:aws:elasticloadbalancing:ap-south-1:123456789012:loadbalancer/app/payorch/1", dns_name = "Payorch-1.elb.amazonaws.com", arn_suffix = "app/payorch/1" } }
  mock_resource "aws_lb_target_group" { defaults = { arn = "arn:aws:elasticloadbalancing:ap-south-1:123456789012:targetgroup/payorch/1", arn_suffix = "targetgroup/payorch/1" } }
  mock_resource "aws_lb_listener" { defaults = { arn = "arn:aws:elasticloadbalancing:ap-south-1:123456789012:listener/app/payorch/1/2" } }
  mock_resource "aws_acm_certificate" { defaults = { arn = "arn:aws:acm:ap-south-1:123456789012:certificate/1" } }
  mock_resource "aws_sns_topic" { defaults = { arn = "arn:aws:sns:ap-south-1:123456789012:payorch-alerts" } }
  mock_resource "aws_sqs_queue" { defaults = { arn = "arn:aws:sqs:ap-south-1:123456789012:payorch-events" } }
  mock_resource "aws_ecs_task_definition" { defaults = { arn = "arn:aws:ecs:ap-south-1:123456789012:task-definition/x:1" } }
  mock_resource "aws_ecs_cluster" { defaults = { arn = "arn:aws:ecs:ap-south-1:123456789012:cluster/payorch" } }
  mock_resource "aws_service_discovery_service" { defaults = { arn = "arn:aws:servicediscovery:ap-south-1:123456789012:service/srv-1" } }
  mock_resource "aws_cloudwatch_log_group" { defaults = { arn = "arn:aws:logs:ap-south-1:123456789012:log-group:/payorch/x" } }
  mock_resource "aws_secretsmanager_secret_version" { defaults = { secret_arn = "arn:aws:secretsmanager:ap-south-1:123456789012:secret:payorch-1" } }
  mock_resource "aws_db_instance" { defaults = { address = "db.internal", master_user_secret = [{ secret_arn = "arn:aws:secretsmanager:ap-south-1:123456789012:secret:rds-1" }] } }
}
mock_provider "tls" {}

variables {
  registry      = "123456789012.dkr.ecr.ap-south-1.amazonaws.com"
  image_tag     = "0123456789abcdef"
  allowed_cidrs = ["203.0.113.7/32"]
  alert_email   = "someone@example.com"
}

run "the_whole_stack_can_be_created" {
  assert {
    condition     = output.url == "https://payorch-1.elb.amazonaws.com"
    error_message = "Browsers send the host in lower case, and the dashboard compares it."
  }
}

run "opening_it_to_everyone_needs_a_real_certificate" {
  command = plan
  variables { allowed_cidrs = ["0.0.0.0/0"] }
  expect_failures = [var.allowed_cidrs]
}

run "a_moving_image_tag_is_refused" {
  command = plan
  variables { image_tag = "latest" }
  expect_failures = [var.image_tag]
}
