# 회원 프로필 사진을 앱 버킷에 저장한다 (API-ID-006 내 프로필 수정). ③단계(run_stage_enabled)에서만 만든다
#
#   1) identity-service가 사진을 받아 검사한 뒤 images/profile/ 아래에 올린다
#   2) 화면은 CloudFront 주소로 읽는다. images는 이미 공개 경로라서 올리는 즉시 공개된다 (var.cdn_public_prefixes)
#   3) 사진을 바꾸거나 저장이 거절되면 identity-service가 쓰지 않는 사진을 지운다

locals {
  # identity-service의 PROFILE_IMAGE_PREFIX 기본값과 같아야 한다 (identity-service/src/main/resources/application.yml)
  profile_image_prefix = "images/profile"

  # identity-service에 넘기는 값. 비밀값 없음
  profile_image_env = local.run ? {
    AWS_REGION                    = var.region # Java SDK가 읽는 표준 이름
    PROFILE_IMAGE_BUCKET          = aws_s3_bucket.app.bucket
    PROFILE_IMAGE_PUBLIC_BASE_URL = "https://${aws_cloudfront_distribution.main[0].domain_name}" # 끝에 / 없음
  } : {}
}

# ---------- 태스크 역할: identity-service 컨테이너 안의 AWS SDK가 쓴다 ----------
# 올리기와 지우기만 된다. 목록 보기 · 읽기가 없다.
# 버전 관리 중인 버킷이라 지운 사진은 바로 열리지 않게 되고, 이전 버전으로 7일 남았다가 지워진다 (s3.tf expire-noncurrent)
resource "aws_iam_role" "identity_task" {
  count = local.run ? 1 : 0

  name               = "${var.name}-ecs-task-identity-service"
  description        = "Task role for identity-service: profile images in the app bucket only"
  assume_role_policy = data.aws_iam_policy_document.ecs_task_execution_trust.json
  tags               = { Service = "identity-service" }
}

data "aws_iam_policy_document" "identity_task" {
  count = local.run ? 1 : 0

  statement {
    sid       = "PutAndDeleteProfileImages"
    actions   = ["s3:PutObject", "s3:DeleteObject"]
    resources = ["${aws_s3_bucket.app.arn}/${local.profile_image_prefix}/*"]
  }
}

resource "aws_iam_role_policy" "identity_task" {
  count = local.run ? 1 : 0

  name   = "profile-images"
  role   = aws_iam_role.identity_task[0].id
  policy = data.aws_iam_policy_document.identity_task[0].json

  lifecycle {
    precondition {
      condition     = anytrue([for p in var.cdn_public_prefixes : startswith("${local.profile_image_prefix}/", "${p}/")])
      error_message = "프로필 사진 경로가 cdn_public_prefixes 안에 없어요. 저장해도 화면에서 열리지 않아요."
    }
  }
}
