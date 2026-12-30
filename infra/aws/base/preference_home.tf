# 홈 스와이프: preference-service가 catalog의 추천판을 받아 오게 한다. 기본은 꺼짐 (var.preference_home)
#
#   1) 컨테이너가 켜질 때 속성 사전 파일을 S3에서 받는다. 상품을 적재할 때 올린 배치 안의 파일을 그대로 쓴다
#   2) preference-service가 추천판을 1분마다 확인하고, 사전 파일 · 버전 · 해시가 모두 맞으면 받아들인다
#
# 파일을 받지 못해도 서비스는 켜진다. 홈 카드만 503이고 찜과 온보딩은 돈다.
# 받는 일은 이미지에 있는 curl로 한다 (preference_home_start.sh). 컨테이너를 더하지 않고 앱 코드도 바꾸지 않는다.
# 순서와 확인 방법은 infra/aws/README.md의 "홈 스와이프 켜기"

locals {
  preference_home = local.run ? var.preference_home : null

  preference_dictionary_key = local.preference_home == null ? "" : "${local.catalog_load_prefix}/${local.preference_home.batch_id}/raw/attribute-dictionary.json"

  # preference-service에 넘기는 값. 비밀값 없음
  preference_home_env = local.preference_home == null ? {} : {
    PREFERENCE_HOME_APPROVED_DICTIONARY      = local.preference_home.dictionary_version
    PREFERENCE_HOME_APPROVED_SAFETY_METADATA = local.preference_home.safety_metadata
    PREFERENCE_SNAPSHOT_ENABLED              = "true"
    PREFERENCE_SNAPSHOT_DICTIONARY_SHA256    = local.preference_home.dictionary_sha256
    # 이미지의 앱 계정은 /app에 쓰지 못해서 /tmp를 쓴다. 태스크가 꺼지면 사라진다
    PREFERENCE_SNAPSHOT_DICTIONARY_FILE = "/tmp/preference-dictionary/attribute-dictionary.json"
    DICTIONARY_REGION                   = var.region
    DICTIONARY_URL                      = "https://${aws_s3_bucket.app.bucket_regional_domain_name}/${local.preference_dictionary_key}"
  }

  # 이미지의 시작 명령을 바꾸는 컨테이너 { 컨테이너 = 시작 명령 } (ecs.tf)
  container_entry_point = local.preference_home == null ? {} : {
    "preference-service" = ["sh", "-c", file("${path.module}/preference_home_start.sh")]
  }
}

# ---------- 태스크 역할: 속성 사전 파일 하나만 읽는다 ----------
# 목록 보기가 없어서 파일이 없어도 S3가 404 대신 403을 준다
resource "aws_iam_role" "preference_task" {
  count = local.preference_home == null ? 0 : 1

  name               = "${var.name}-ecs-task-preference-service"
  description        = "Task role for preference-service: read the attribute dictionary file only"
  assume_role_policy = data.aws_iam_policy_document.ecs_task_execution_trust.json
  tags               = { Service = "preference-service" }

  lifecycle {
    precondition {
      condition     = strcontains(file("${path.module}/../../../docker/java/Dockerfile"), "exec java $${JAVA_OPTS} -jar /app/app.jar")
      error_message = "docker/java/Dockerfile의 ENTRYPOINT가 바뀌었어요. preference_home_start.sh의 마지막 줄도 같게 고쳐 주세요."
    }
  }
}

data "aws_iam_policy_document" "preference_task" {
  count = local.preference_home == null ? 0 : 1

  statement {
    sid       = "ReadAttributeDictionary"
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.app.arn}/${local.preference_dictionary_key}"]
  }
}

resource "aws_iam_role_policy" "preference_task" {
  count = local.preference_home == null ? 0 : 1

  name   = "attribute-dictionary"
  role   = aws_iam_role.preference_task[0].id
  policy = data.aws_iam_policy_document.preference_task[0].json
}
