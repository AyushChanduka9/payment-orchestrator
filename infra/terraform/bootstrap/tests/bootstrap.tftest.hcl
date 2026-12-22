mock_provider "aws" {
  mock_data "aws_caller_identity" { defaults = { account_id = "123456789012" } }
  mock_resource "aws_iam_openid_connect_provider" { defaults = { arn = "arn:aws:iam::123456789012:oidc-provider/token.actions.githubusercontent.com" } }
  mock_resource "aws_s3_bucket" { defaults = { arn = "arn:aws:s3:::payorch-state" } }
  mock_resource "aws_ecr_repository" { defaults = { arn = "arn:aws:ecr:ap-south-1:123456789012:repository/x" } }
  mock_data "aws_iam_policy_document" { defaults = { json = "{\"Version\":\"2012-10-17\",\"Statement\":[]}" } }
}

variables {
  alert_email       = "someone@example.com"
  github_repository = "someone/payment-orchestrator"
}

run "each_github_role_trusts_one_kind_of_job_in_one_repository" {
  assert {
    condition     = one([for c in data.aws_iam_policy_document.github_trust["deploy"].statement[0].condition : c.values if endswith(c.variable, ":sub")]) == tolist(["repo:someone/payment-orchestrator:environment:production"])
    error_message = "Deploying must need the approved environment."
  }
  assert {
    condition     = alltrue([for d in data.aws_iam_policy_document.github_trust : alltrue([for c in d.statement[0].condition : c.test == "StringEquals"])])
    error_message = "No wildcards in who may take a role."
  }
}

run "without_a_repository_github_gets_nothing" {
  variables { github_repository = "" }
  assert {
    condition     = length(aws_iam_role.github) == 0 && length(aws_iam_openid_connect_provider.github) == 0
    error_message = "GitHub must not get access unless asked for."
  }
}

run "a_wildcard_repository_is_refused" {
  command = plan
  variables { github_repository = "someone/*" }
  expect_failures = [var.github_repository]
}
