terraform {
  required_version = ">= 1.6.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 5.0"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.6"
    }
  }

  # 원격 상태 저장소(S3) 준비 후 아래 블록의 주석을 해제해 활성화합니다.
  # backend "s3" {
  #   bucket       = "yorijori-terraform-state-ap-northeast-2"
  #   key          = "backend/prod/terraform.tfstate"
  #   region       = "ap-northeast-2"
  #   encrypt      = true
  #   use_lockfile = true
  # }
}

provider "aws" {
  region = var.aws_region

  default_tags {
    tags = local.common_tags
  }
}
