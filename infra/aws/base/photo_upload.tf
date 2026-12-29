# 게시 사진 업로드 (API-COM-018 업로드 주소 발급, API-COM-016 게시). ③단계(run_stage_enabled)에서만 만든다
#
#   1) community-service가 임시 경로에 올릴 presigned PUT 주소를 만든다 (사진마다 하나, 5분)
#   2) 브라우저가 그 주소로 S3에 바로 올린다. 다른 주소(origin)로 보내는 요청이라 버킷 CORS가 필요하다
#   3) 게시할 때 community-service가 임시 사진을 읽어 검사하고, 정식 경로에 올린 뒤 임시 사진을 지운다
#   4) 회원이 탈퇴하면 community-service가 그 회원의 게시 사진을 지운다 (FN-MY-013, EVT-001)
#   5) 게시하지 않은 임시 사진은 1일 규칙(s3.tf expire-photo-tmp)이 지운다
#
# 정식 경로는 CloudFront 공개 경로(community) 안이고, 임시 경로는 막혀 있다 (var.cdn_public_prefixes, cdn_blocked_prefixes).

locals {
  photo_tmp_prefix     = "community/tmp"
  photo_publish_prefix = "community/feeds" # TODO(team): 경로 이름은 community 담당과 확인 전 제안값

  # community-service에 넘기는 값. 비밀값 없음. TODO(team): 이름은 community 담당과 확인 전 제안값
  photo_env = local.run ? {
    AWS_REGION            = var.region # SDK가 읽는 표준 이름
    PHOTO_BUCKET          = aws_s3_bucket.app.bucket
    PHOTO_TMP_PREFIX      = local.photo_tmp_prefix
    PHOTO_PUBLISH_PREFIX  = local.photo_publish_prefix
    PHOTO_PUBLIC_BASE_URL = "https://${aws_cloudfront_distribution.main[0].domain_name}"
  } : {}
}

# CORS 설정은 버킷당 하나만 둘 수 있다. 규칙이 더 필요하면 여기에 추가한다
# CloudFront는 버킷만 참조하고 이 설정은 둘 다 참조해서 서로 물리지 않는다
# TODO(team): 로컬 개발 화면(예: http://localhost:포트)에서도 올릴지 정하면 allowed_origins에 더한다
resource "aws_s3_bucket_cors_configuration" "app" {
  count  = local.run ? 1 : 0
  bucket = aws_s3_bucket.app.id

  cors_rule {
    id              = "photo-upload"
    allowed_methods = ["PUT"]
    allowed_origins = ["https://${aws_cloudfront_distribution.main[0].domain_name}"]
    allowed_headers = ["content-type"]
    max_age_seconds = 3600
  }
}

# ---------- 태스크 역할: community-service 컨테이너 안의 AWS SDK가 쓴다 ----------
# presigned 주소는 만든 역할의 권한으로 동작하므로 임시 경로 PutObject도 이 역할에 있어야 한다.
# 목록 보기(ListBucket)가 없어서, 없는 파일을 물으면 S3가 404가 아니라 403을 준다.
resource "aws_iam_role" "community_task" {
  count = local.run ? 1 : 0

  name               = "${var.name}-ecs-task-community-service"
  description        = "Task role for community-service: feed photo paths in the app bucket only"
  assume_role_policy = data.aws_iam_policy_document.ecs_task_execution_trust.json
  tags               = { Service = "community-service" }
}

data "aws_iam_policy_document" "community_task" {
  count = local.run ? 1 : 0

  statement {
    sid       = "UseTmpPhotos"
    actions   = ["s3:PutObject", "s3:GetObject", "s3:DeleteObject"]
    resources = ["${aws_s3_bucket.app.arn}/${local.photo_tmp_prefix}/*"]
  }

  statement {
    # 버전 관리 중이라 지운 사진은 바로 열리지 않게 되고, 이전 버전으로 7일 남았다가 지워진다 (s3.tf expire-noncurrent)
    sid       = "PublishPhotos"
    actions   = ["s3:PutObject", "s3:DeleteObject"]
    resources = ["${aws_s3_bucket.app.arn}/${local.photo_publish_prefix}/*"]
  }
}

resource "aws_iam_role_policy" "community_task" {
  count = local.run ? 1 : 0

  name   = "feed-photos"
  role   = aws_iam_role.community_task[0].id
  policy = data.aws_iam_policy_document.community_task[0].json

  lifecycle {
    precondition {
      condition     = contains(var.cdn_blocked_prefixes, local.photo_tmp_prefix)
      error_message = "사진 임시 경로가 cdn_blocked_prefixes에 없어요. 게시 전 사진이 CloudFront로 공개돼요."
    }
  }
}
