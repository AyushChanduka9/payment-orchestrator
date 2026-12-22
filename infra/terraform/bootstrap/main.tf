# What stays when the stack is torn down: the Terraform state, the images and GitHub's way in.
# Applied once by hand with the owner's own login (docs/DEPLOY.md). Costs next to nothing.

data "aws_caller_identity" "me" {}

locals {
  account = data.aws_caller_identity.me.account_id
  images  = toset(["payments-api", "payments-worker", "simulator", "dashboard", "migrate", "prometheus"])
}

resource "aws_s3_bucket" "state" {
  bucket = "payorch-terraform-state-${local.account}"
  lifecycle { prevent_destroy = true }
}

resource "aws_s3_bucket_versioning" "state" {
  bucket = aws_s3_bucket.state.id
  versioning_configuration { status = "Enabled" } # an overwritten state can be brought back
}

resource "aws_s3_bucket_server_side_encryption_configuration" "state" {
  bucket = aws_s3_bucket.state.id
  rule {
    apply_server_side_encryption_by_default { sse_algorithm = "AES256" }
  }
}

resource "aws_s3_bucket_public_access_block" "state" {
  bucket                  = aws_s3_bucket.state.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_ecr_repository" "image" {
  for_each             = local.images
  name                 = "payorch/${each.key}"
  image_tag_mutability = "IMMUTABLE" # a tag is a commit, and stays that commit
  image_scanning_configuration { scan_on_push = true }
}

resource "aws_ecr_lifecycle_policy" "image" {
  for_each   = aws_ecr_repository.image
  repository = each.value.name
  policy = jsonencode({ rules = [{
    rulePriority = 1
    description  = "keep the last 10 images"
    selection    = { tagStatus = "any", countType = "imageCountMoreThan", countNumber = 10 }
    action       = { type = "expire" }
  }] })
}
