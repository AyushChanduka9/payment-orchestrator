terraform {
  required_version = ">= 1.11" # secrets that never reach the state file ("write-only" arguments)
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.75"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.9"
    }
    tls = {
      source  = "hashicorp/tls"
      version = "~> 4.4"
    }
  }
  # The bucket name is given at init time: it contains the account number (scripts/cloud.sh does it).
  backend "s3" {
    key          = "stack.tfstate"
    encrypt      = true
    use_lockfile = true # two people (or jobs) cannot change the stack at the same time
  }
}

provider "aws" {
  region = var.region
  default_tags { tags = { project = "payorch", part = "stack" } }
}
