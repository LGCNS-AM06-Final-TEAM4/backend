terraform {
  required_version = ">= 1.17, < 2.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.75"
    }
  }

  # 상태는 bootstrap이 만든 S3 버킷에 저장한다.
  # 버킷 이름(계정 ID 포함)은 코드에 적지 않고 init 때 넘긴다:
  #   terraform init -backend-config="bucket=yorijori-tfstate-<계정ID>"
  # use_lockfile: S3에 잠금 파일을 둬서 두 사람이 동시에 apply 하지 못하게 한다 (DynamoDB 필요 없음)
  backend "s3" {
    key          = "base/terraform.tfstate"
    region       = "ap-northeast-2"
    encrypt      = true
    use_lockfile = true
  }
}

provider "aws" {
  region = var.region

  # 모든 리소스에 기본 태그 Project · Env · Service를 붙인다. Service는 리소스마다 덮어쓴다
  default_tags {
    tags = {
      Project = "yorijori"
      Env     = var.env
      Service = "infra"
    }
  }
}
