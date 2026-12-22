# GitHub proves who it is with a signed token per job (OIDC), so no AWS key is stored in GitHub.
# Three roles, each for one job, and AWS checks which job is asking.

locals {
  github = var.github_repository == "" ? {} : {
    # Any pull request of this repository. (GitHub gives forks no token.)
    plan = "repo:${var.github_repository}:pull_request"
    # Only what is merged to main.
    images = "repo:${var.github_repository}:ref:refs/heads/main"
    # Only a job in the "production" environment, which waits for a person's approval.
    deploy = "repo:${var.github_repository}:environment:production"
  }
}

resource "aws_iam_openid_connect_provider" "github" {
  count          = length(local.github) == 0 ? 0 : 1
  url            = "https://token.actions.githubusercontent.com"
  client_id_list = ["sts.amazonaws.com"]
}

data "aws_iam_policy_document" "github_trust" {
  for_each = local.github
  statement {
    actions = ["sts:AssumeRoleWithWebIdentity"]
    principals {
      type        = "Federated"
      identifiers = [aws_iam_openid_connect_provider.github[0].arn]
    }
    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:aud"
      values   = ["sts.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:sub"
      values   = [each.value]
    }
  }
}

resource "aws_iam_role" "github" {
  for_each           = local.github
  name               = "payorch-github-${each.key}"
  assume_role_policy = data.aws_iam_policy_document.github_trust[each.key].json
}

# plan: may look, but not read secret values. The workflow plans with -refresh=false.
resource "aws_iam_role_policy_attachment" "plan" {
  count      = length(local.github) == 0 ? 0 : 1
  role       = aws_iam_role.github["plan"].name
  policy_arn = "arn:aws:iam::aws:policy/job-function/ViewOnlyAccess"
}

data "aws_iam_policy_document" "plan" {
  statement {
    actions   = ["s3:GetObject", "s3:ListBucket"]
    resources = [aws_s3_bucket.state.arn, "${aws_s3_bucket.state.arn}/*"]
  }
}

resource "aws_iam_role_policy" "plan" {
  count  = length(local.github) == 0 ? 0 : 1
  name   = "read-state"
  role   = aws_iam_role.github["plan"].id
  policy = data.aws_iam_policy_document.plan.json
}

data "aws_iam_policy_document" "images" {
  statement {
    actions   = ["ecr:GetAuthorizationToken"] # this action has no resource to limit it to
    resources = ["*"]
  }
  statement {
    actions = [
      "ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:CompleteLayerUpload", "ecr:DescribeImages",
      "ecr:GetDownloadUrlForLayer", "ecr:InitiateLayerUpload", "ecr:PutImage", "ecr:UploadLayerPart",
    ]
    resources = [for r in aws_ecr_repository.image : r.arn]
  }
}

resource "aws_iam_role_policy" "images" {
  count  = length(local.github) == 0 ? 0 : 1
  name   = "push-images"
  role   = aws_iam_role.github["images"].id
  policy = data.aws_iam_policy_document.images.json
}

# deploy: creates and deletes the whole stack, so it is powerful. What keeps it safe is who can use
# it: only a job a person has approved.
resource "aws_iam_role_policy_attachment" "deploy" {
  count      = length(local.github) == 0 ? 0 : 1
  role       = aws_iam_role.github["deploy"].name
  policy_arn = "arn:aws:iam::aws:policy/PowerUserAccess"
}

data "aws_iam_policy_document" "deploy" {
  statement {
    # Roles for the tasks. Names are limited to payorch-task-*, so it cannot touch its own role.
    actions = [
      "iam:CreateRole", "iam:DeleteRole", "iam:GetRole", "iam:TagRole", "iam:UntagRole", "iam:UpdateRole",
      "iam:UpdateAssumeRolePolicy", "iam:PutRolePolicy", "iam:GetRolePolicy", "iam:DeleteRolePolicy",
      "iam:ListRolePolicies", "iam:ListAttachedRolePolicies", "iam:ListInstanceProfilesForRole",
    ]
    resources = ["arn:aws:iam::${local.account}:role/payorch-task-*"]
  }
  statement {
    actions   = ["iam:PassRole"]
    resources = ["arn:aws:iam::${local.account}:role/payorch-task-*"]
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["ecs-tasks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role_policy" "deploy" {
  count  = length(local.github) == 0 ? 0 : 1
  name   = "task-roles"
  role   = aws_iam_role.github["deploy"].id
  policy = data.aws_iam_policy_document.deploy.json
}
