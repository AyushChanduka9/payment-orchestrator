terraform {
  required_version = ">= 1.11" # secrets that never reach the state file ("write-only" arguments)
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.75"
    }
  }
}

provider "aws" {
  region = var.region
  default_tags { tags = { project = "payorch", part = "bootstrap" } }
}
