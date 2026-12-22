terraform {
  required_version = ">= 1.9"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.75"
    }
  }

  # State is local by default. To keep it in S3 with locking, create the state
  # bucket first (not one managed here), uncomment this block and run
  # `terraform init -migrate-state`. See README.md.
  #
  # backend "s3" {
  #   bucket       = "my-terraform-state-bucket"
  #   key          = "streamcore/aws/terraform.tfstate"
  #   region       = "us-east-1"
  #   encrypt      = true
  #   use_lockfile = true # S3-native locking; needs Terraform 1.11 or newer
  # }
}

provider "aws" {
  region = var.region

  default_tags {
    tags = merge({ Project = var.name, ManagedBy = "terraform" }, var.tags)
  }
}
