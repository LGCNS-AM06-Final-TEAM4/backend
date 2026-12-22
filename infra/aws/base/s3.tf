# 앱 S3 버킷 하나 (사용신청서 v2.11: S3 × 1 · 5GB / AWS 구성도 v41: 앱 화면 · 이미지 · 사진 · 적재 CSV)
#
# 밖에서 직접 열 수 없는 비공개 버킷이다. CloudFront(OAC)만 읽게 하는 정책은 ③단계에서 CloudFront와 함께 더한다.
# TODO(③단계): 적재 CSV도 같은 버킷에 있으니, CloudFront에는 앱 화면 · 이미지 경로만 열어 준다
# TODO(team): 커뮤니티 사진을 브라우저가 직접 올리는지(presigned URL), 서비스를 거치는지. 직접이면 CORS가 필요하다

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
}

resource "aws_s3_bucket_policy" "app" {
  bucket     = aws_s3_bucket.app.id
  policy     = data.aws_iam_policy_document.app_bucket.json
  depends_on = [aws_s3_bucket_public_access_block.app]
}
