# 조합 생성: 비공개 레시피 파일과 worker 컨테이너. 둘 다 기본은 꺼짐이고, 켜야 태스크 정의와 권한이 바뀐다
#
#   1) combination-service(API)가 켜질 때 앱 버킷의 private/combination/ 파일을 받아 SHA-256을 확인하고 태스크 안에 둔다.
#      받지 못해도 API는 켜지고 조합 생성 접수만 503이다. 5초, 30초, 그 뒤로는 5분마다 다시 받는다
#   2) 접수된 작업은 DB에 쌓이고, 같은 태스크의 combination-worker가 꺼내 계산한다
#
# worker는 레시피 파일을 읽지 않는다. 필요한 값은 접수할 때 DB에 함께 저장되고, worker는 GENERATION_DATA_PATH가 있는지만 본다.
# 순서와 확인 방법은 infra/aws/README.md의 "조합 생성 켜기"

locals {
  generation_data   = local.run ? var.combination_generation_data : null
  generation_worker = local.run && var.combination_worker_enabled

  # 컨테이너 안의 경로. 이미지의 앱 계정은 /app에 쓰지 못해서 /tmp를 쓴다. 태스크가 꺼지면 사라진다
  generation_data_path = "/tmp/generation-data/generation-data.json"

  # API에 넘기는 값. 비밀값 없음. S3_EXPECTED_BUCKET_OWNER와 AWS_DEFAULT_REGION은 image_upload.tf가 넣는다
  generation_data_env = local.generation_data == null ? {} : {
    GENERATION_DATA_PATH   = local.generation_data_path
    GENERATION_DATA_BUCKET = aws_s3_bucket.app.bucket
    GENERATION_DATA_KEY    = local.generation_data.key
    GENERATION_DATA_SHA256 = local.generation_data.sha256
  }

  generation_worker_container = {
    command = ["python", "-m", "app.workers.generation", "--candidate-factory", "app.services.generation_sources:create_candidates"]
    env = {
      DB_HOST                = one(aws_db_instance.main[*].address)
      SPRING_PROFILES_ACTIVE = "prod"
      CATALOG_SERVICE_URL    = local.catalog_uri
      PREFERENCE_SERVICE_URL = local.preference_uri
      GENERATION_DATA_PATH   = local.generation_data_path
      # LLM_MODE는 넣지 않는다(mock). 간식 · 음료 추천 문구를 OpenAI 없이 만든다. live로 바꾸면 조합마다 OpenAI 요금이 더 든다
    }
    secrets = [
      { name = "DB_PASSWORD", arn = aws_secretsmanager_secret.service["combination-service"].arn },
      local.secret_ref.internal_api,
    ]
  }
}

# ---------- 권한: combination 태스크만 이 파일 하나를 읽는다 ----------
# 목록 보기는 없다. 파일이 없어도 S3가 404 대신 403(AccessDenied)을 준다
data "aws_iam_policy_document" "generation_data" {
  count = local.generation_data == null ? 0 : 1

  statement {
    sid       = "ReadGenerationData"
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.app.arn}/${local.generation_data.key}"]
  }
}

resource "aws_iam_role_policy" "generation_data" {
  count = local.generation_data == null ? 0 : 1

  name   = "generation-data"
  role   = aws_iam_role.combination_task[0].id
  policy = data.aws_iam_policy_document.generation_data[0].json
}
