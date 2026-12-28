# 앱 S3 버킷 하나 (사용신청서 v2.11: S3 × 1 · 5GB / AWS 구성도 v41: 앱 화면 · 이미지 · 사진 · 적재 CSV)
#
# 밖에서 직접 열 수 없는 비공개 버킷이다. ③단계에서 CloudFront(OAC)가 앱 화면 · 공개 이미지 경로만 읽게 한다.
# 적재 CSV도 같은 버킷에 있어서, CloudFront에 버킷 전체가 아니라 경로를 골라 열어 준다 (var.cdn_*_prefix*).
# 게시 사진은 presigned URL로 브라우저가 바로 올린다 (photo_upload.tf).
# 프로필 사진은 identity-service가 받아서 올린다 (profile_image.tf).

resource "aws_s3_bucket" "app" {
  # 버킷 이름은 전 세계에서 유일해야 해서 계정 ID를 붙인다
  bucket = "${var.name}-app-${data.aws_caller_identity.current.account_id}"
  tags   = { Service = "s3" }
}

resource "aws_s3_bucket_public_access_block" "app" {
  bucket                  = aws_s3_bucket.app.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "app" {
  bucket = aws_s3_bucket.app.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "app" {
  bucket = aws_s3_bucket.app.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

# HTTPS가 아닌 요청은 거부
data "aws_iam_policy_document" "app_bucket" {
  statement {
    sid       = "DenyInsecureTransport"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [aws_s3_bucket.app.arn, "${aws_s3_bucket.app.arn}/*"]

    principals {
      type        = "*"
      identifiers = ["*"]
    }

    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }

  # ③단계: 우리 CloudFront 배포만, 앱 화면 · 공개 이미지 경로만 읽는다. 적재 CSV 경로는 열지 않는다
  dynamic "statement" {
    for_each = var.run_stage_enabled ? [1] : []
    content {
      sid     = "AllowCloudFrontReadPublicPaths"
      effect  = "Allow"
      actions = ["s3:GetObject"]
      resources = [
        for prefix in concat([var.cdn_web_prefix], var.cdn_public_prefixes) : "${aws_s3_bucket.app.arn}/${prefix}/*"
      ]

      principals {
        type        = "Service"
        identifiers = ["cloudfront.amazonaws.com"]
      }

      condition {
        test     = "StringEquals"
        variable = "AWS:SourceArn"
        values   = [aws_cloudfront_distribution.main[0].arn]
      }
    }
  }

  # 공개 경로 안의 업로드 임시 폴더(community/tmp)는 CloudFront로도 열지 않는다
  dynamic "statement" {
    for_each = var.run_stage_enabled && length(var.cdn_blocked_prefixes) > 0 ? [1] : []
    content {
      sid       = "DenyCloudFrontBlockedPaths"
      effect    = "Deny"
      actions   = ["s3:GetObject"]
      resources = [for prefix in var.cdn_blocked_prefixes : "${aws_s3_bucket.app.arn}/${prefix}/*"]

      principals {
        type        = "Service"
        identifiers = ["cloudfront.amazonaws.com"]
      }
    }
  }
}

resource "aws_s3_bucket_policy" "app" {
  bucket     = aws_s3_bucket.app.id
  policy     = data.aws_iam_policy_document.app_bucket.json
  depends_on = [aws_s3_bucket_public_access_block.app]
}

# 덮어쓰거나 잘못 지운 파일을 되돌릴 수 있게 이전 버전을 남긴다 (아래 규칙으로 7일만 보관)
resource "aws_s3_bucket_versioning" "app" {
  bucket = aws_s3_bucket.app.id
  versioning_configuration {
    status = "Enabled"
  }
}

# 수명주기 설정은 버킷당 하나만 둘 수 있다. 규칙이 더 필요하면 여기에 추가한다
resource "aws_s3_bucket_lifecycle_configuration" "app" {
  bucket     = aws_s3_bucket.app.id
  depends_on = [aws_s3_bucket_versioning.app]

  # 중단된 멀티파트 업로드 조각은 1일 뒤 지운다
  rule {
    id     = "abort-incomplete-multipart"
    status = "Enabled"
    filter {}
    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }

  # 이전 버전은 7일 뒤 지운다
  rule {
    id     = "expire-noncurrent"
    status = "Enabled"
    filter {}
    noncurrent_version_expiration {
      noncurrent_days = 7
    }
  }

  # 게시하지 않은 임시 사진. 만료일은 다음 UTC 자정으로 올림해서 실제로는 올린 뒤 1~2일 사이에 지워진다
  # 버전 관리 중이라 만료되면 이전 버전으로 남는다. 위 7일보다 짧은 1일을 두면 짧은 쪽이 적용된다
  # 남은 삭제 표시(delete marker)는 days 규칙이 같이 정리한다
  dynamic "rule" {
    for_each = var.run_stage_enabled ? [1] : []
    content {
      id     = "expire-photo-tmp"
      status = "Enabled"

      filter {
        prefix = "${local.photo_tmp_prefix}/"
      }

      expiration {
        days = 1
      }

      noncurrent_version_expiration {
        noncurrent_days = 1
      }
    }
  }
}
