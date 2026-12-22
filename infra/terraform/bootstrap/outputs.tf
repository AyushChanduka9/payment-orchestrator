output "state_bucket" { value = aws_s3_bucket.state.bucket }
output "registry" { value = "${local.account}.dkr.ecr.${var.region}.amazonaws.com" }
output "github_roles" { value = { for k, r in aws_iam_role.github : k => r.arn } }
