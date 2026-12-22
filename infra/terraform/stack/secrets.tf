# Every secret is made up here and written straight to Secrets Manager. "ephemeral" and "_wo"
# (write-only) mean that Terraform does not store the values, neither in its state nor in a plan.

locals {
  secret_names = ["db_password", "admin_key", "merchant_key", "merchant_signing", "dashboard_password",
  "gateway_alpha", "gateway_beta", "gateway_gamma"]
}

ephemeral "random_password" "generated" {
  for_each = toset(local.secret_names)
  length   = 40
  special  = false # they travel through URLs, headers and SQL; 40 letters and digits are plenty
}

resource "aws_secretsmanager_secret" "app" {
  name_prefix             = "${local.name}-"
  description             = "Generated keys of the payment orchestrator"
  recovery_window_in_days = var.keep_data ? 7 : 0
}

resource "aws_secretsmanager_secret_version" "app" {
  secret_id                = aws_secretsmanager_secret.app.id
  secret_string_wo         = jsonencode({ for k in local.secret_names : k => ephemeral.random_password.generated[k].result })
  secret_string_wo_version = var.secrets_version
}

locals {
  # How ECS names one value inside a JSON secret.
  secret = { for k in local.secret_names : k => "${aws_secretsmanager_secret_version.app.secret_arn}:${k}::" }
}
