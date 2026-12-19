# bootstrap: Terraform 상태 파일(tfstate)을 보관할 S3 버킷 하나만 만든다.
# base 스택이 이 버킷에 상태를 저장한다. 이 스택의 상태는 로컬 파일로 두고 커밋하지 않는다 (.gitignore).
# 처음 한 번만 apply 한다.

terraform {
  required_version = ">= 1.17, < 2.0"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.75"
    }
  }
}

provider "aws" {
  region = "ap-northeast-2"
  default_tags {
    tags = {
      Project = "yorijori"
      Env     = "dev"
      Service = "terraform"
    }
  }
}

data "aws_caller_identity" "current" {}

# 버킷 이름은 전 세계에서 유일해야 해서 계정 ID를 붙인다
resource "aws_s3_bucket" "tfstate" {
  bucket = "yorijori-tfstate-${data.aws_caller_identity.current.account_id}"

  # 상태 파일이 사라지면 Terraform이 만든 리소스를 관리할 수 없게 된다
  lifecycle {
    prevent_destroy = true
  }
}

# 실수로 덮어써도 예전 버전으로 되돌릴 수 있게
resource "aws_s3_bucket_versioning" "tfstate" {
  bucket = aws_s3_bucket.tfstate.id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "tfstate" {
  bucket = aws_s3_bucket.tfstate.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_s3_bucket_public_access_block" "tfstate" {
  bucket                  = aws_s3_bucket.tfstate.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "tfstate" {
  bucket = aws_s3_bucket.tfstate.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

# HTTPS가 아닌 요청은 거부
resource "aws_s3_bucket_policy" "tfstate" {
  bucket = aws_s3_bucket.tfstate.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "DenyInsecureTransport"
      Effect    = "Deny"
      Principal = "*"
      Action    = "s3:*"
      Resource  = [aws_s3_bucket.tfstate.arn, "${aws_s3_bucket.tfstate.arn}/*"]
      Condition = { Bool = { "aws:SecureTransport" = "false" } }
    }]
  })
  depends_on = [aws_s3_bucket_public_access_block.tfstate]
}

# 오래된 상태 파일 버전은 90일 뒤 지운다 (비용 · 정리)
resource "aws_s3_bucket_lifecycle_configuration" "tfstate" {
  bucket = aws_s3_bucket.tfstate.id
  rule {
    id     = "expire-old-versions"
    status = "Enabled"
    filter {}
    noncurrent_version_expiration {
      noncurrent_days = 90
    }
  }
  depends_on = [aws_s3_bucket_versioning.tfstate]
}

output "tfstate_bucket" {
  description = "base 스택 init 때 -backend-config=\"bucket=...\" 에 넣는 이름"
  value       = aws_s3_bucket.tfstate.bucket
}
