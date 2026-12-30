# combination이 만든 이미지를 앱 버킷에 바로 저장한다. ③단계(run_stage_enabled)에서만 만든다
#
#   1) combination-service가 Cloudflare에서 이미지를 받아 images/combination/<env>/ 아래에 올린다
#   2) 화면은 CloudFront 주소로 읽는다. images는 이미 공개 경로라서 올리는 즉시 공개된다 (var.cdn_public_prefixes)
#
# 여기서는 권한과 환경변수만 준비한다. 저장하는 코드는 combination-service에 아직 없다.
# 경로 · 권한 · 변수 이름은 combination-service/docs/data/s3-iam-infra-handoff.md 3절을 따른다.

locals {
  image_upload_prefix = "images/combination/${var.env}"

  # combination-service에 넘기는 값. 비밀값 없음
  image_upload_env = local.run ? {
    AWS_DEFAULT_REGION       = var.region # boto3가 읽는 이름. boto3는 AWS_REGION을 읽지 않는다
    S3_IMAGE_BUCKET          = aws_s3_bucket.app.bucket
    S3_IMAGE_PREFIX          = "${local.image_upload_prefix}/" # 끝의 /까지 넘긴다. 파일 이름만 뒤에 붙이면 된다
    S3_EXPECTED_BUCKET_OWNER = data.aws_caller_identity.current.account_id
    # 저장한 key 앞에 붙이면 화면에서 여는 주소가 된다 (끝에 / 없음). TODO(team): 이름은 combination 담당과 확인 전 제안값
    S3_IMAGE_PUBLIC_BASE_URL = "https://${aws_cloudfront_distribution.main[0].domain_name}"
  } : {}
}

# ---------- 태스크 역할: combination-service 컨테이너 안의 AWS SDK가 쓴다 ----------
# 이미지는 올리기만 된다 (비공개 레시피 파일 하나를 읽는 권한은 generation_worker.tf에서 켤 때만 붙는다). 목록 보기 · 읽기 · 지우기가 없어서 파일이 있는지는 S3에 묻지 말고 DB에 저장한 key로 판단한다.
resource "aws_iam_role" "combination_task" {
  count = local.run ? 1 : 0

  name               = "${var.name}-ecs-task-combination-service"
  description        = "Task role for combination-service: put generated images in the app bucket only"
  assume_role_policy = data.aws_iam_policy_document.ecs_task_execution_trust.json
  tags               = { Service = "combination-service" }
}

data "aws_iam_policy_document" "combination_task" {
  count = local.run ? 1 : 0

  statement {
    sid       = "PutGeneratedImages"
    actions   = ["s3:PutObject"]
    resources = ["${aws_s3_bucket.app.arn}/${local.image_upload_prefix}/*"]
  }
}

resource "aws_iam_role_policy" "combination_task" {
  count = local.run ? 1 : 0

  name   = "generated-images"
  role   = aws_iam_role.combination_task[0].id
  policy = data.aws_iam_policy_document.combination_task[0].json

  lifecycle {
    precondition {
      condition     = anytrue([for p in var.cdn_public_prefixes : startswith("${local.image_upload_prefix}/", "${p}/")])
      error_message = "이미지 저장 경로가 cdn_public_prefixes 안에 없어요. 저장해도 화면에서 열리지 않아요."
    }
  }
}
