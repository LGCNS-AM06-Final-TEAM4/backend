# ③단계: S3에 올려 둔 상품 묶음(배치)을 catalog DB에 넣는 1회성 ECS 작업 (사용신청서의 "데이터 적재 Batch" 1 vCPU / 2GB)
#
# 여기서는 태스크 정의만 만든다. ECS 서비스가 아니라서 자동으로 실행되지 않고, 사람이 run-task로 돌린다 (README "상품 데이터 넣기").
# catalog 테이블은 catalog-service의 Flyway가 만들므로, catalog-service가 한 번 정상으로 뜬 뒤에 실행한다.
#
#   컨테이너 1) fetch: S3에서 이 배치의 파일 5개를 받아 공유 폴더에 둔다 (DB 비밀번호를 받지 않는다)
#   컨테이너 2) load : fetch가 성공해야 시작한다. 해시를 확인한 뒤 catalog_svc 계정으로 SQL을 돌린다
#
# ACTION 환경변수로 하는 일을 고른다: load(기본, 넣고 대조) · check(대조만) · undo(되돌리기, 경고는 catalog_load_undo.sql 맨 위)
#
# 데이터를 바꿀 때 고치는 곳
#   1) variables.tf의 catalog_load_batch: 배치 번호, manifest.json의 SHA-256, 속성 사전 버전
#   2) catalog_load_check.sql의 예상 건수
#   catalog_load.sql은 상품이 하나도 없을 때만 돈다. 이미 넣은 상품을 새 배치로 바꾸려면 운영 재고를 덮지 않는 SQL이 따로 필요하다.

locals {
  catalog_load_prefix = "catalog/${var.env}/batches/${var.catalog_load_batch.id}"

  # 적재에 쓰는 파일만 받는다. 이름은 배치를 만드는 도구(combination-service/app/data_pipeline/s3_catalog_batch.py)가 정한다
  catalog_load_files = [
    "manifest.json",
    "curated/products.jsonl",
    "raw/allergen-code-dictionary.json",
    "raw/allergen-evidence.jsonl",
    "raw/attribute-dictionary.json",
  ]
}

resource "aws_cloudwatch_log_group" "catalog_load" {
  count = var.run_stage_enabled ? 1 : 0

  name              = "/ecs/${var.name}-${var.env}/catalog-load"
  retention_in_days = var.log_retention_days
  tags              = { Service = "catalog-load" }
}

# 실행 역할: ECS가 태스크를 띄울 때 쓴다. catalog 금고 하나와 자기 로그만
resource "aws_iam_role" "catalog_load_execution" {
  count = var.run_stage_enabled ? 1 : 0

  name               = "${var.name}-ecs-exec-catalog-load"
  description        = "Execution role for the one-off catalog load task: read the catalog secret, write own logs"
  assume_role_policy = data.aws_iam_policy_document.ecs_task_execution_trust.json
  tags               = { Service = "catalog-load" }
}

data "aws_iam_policy_document" "catalog_load_execution" {
  count = var.run_stage_enabled ? 1 : 0

  # IAM은 금고 단위로만 허용할 수 있다. 컨테이너에는 아래 태스크 정의에서 DB_PASSWORD 하나만 넣는다
  statement {
    sid       = "ReadCatalogDbPassword"
    actions   = ["secretsmanager:GetSecretValue"]
    resources = [aws_secretsmanager_secret.service["catalog-service"].arn]
  }

  statement {
    sid       = "WriteOwnLogs"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${aws_cloudwatch_log_group.catalog_load[0].arn}:log-stream:*"]
  }
}

resource "aws_iam_role_policy" "catalog_load_execution" {
  count = var.run_stage_enabled ? 1 : 0

  name   = "execution"
  role   = aws_iam_role.catalog_load_execution[0].id
  policy = data.aws_iam_policy_document.catalog_load_execution[0].json
}

# 태스크 역할: 컨테이너 안의 AWS CLI가 쓴다. 이 배치 폴더의 파일 읽기만 (목록 보기 · 쓰기 · 지우기 없음)
resource "aws_iam_role" "catalog_load_task" {
  count = var.run_stage_enabled ? 1 : 0

  name               = "${var.name}-ecs-task-catalog-load"
  description        = "Task role for the one-off catalog load task: read one batch prefix in the app bucket"
  assume_role_policy = data.aws_iam_policy_document.ecs_task_execution_trust.json
  tags               = { Service = "catalog-load" }
}

data "aws_iam_policy_document" "catalog_load_task" {
  count = var.run_stage_enabled ? 1 : 0

  statement {
    sid       = "ReadOneBatch"
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.app.arn}/${local.catalog_load_prefix}/*"]
  }
}

resource "aws_iam_role_policy" "catalog_load_task" {
  count = var.run_stage_enabled ? 1 : 0

  name   = "read-batch"
  role   = aws_iam_role.catalog_load_task[0].id
  policy = data.aws_iam_policy_document.catalog_load_task[0].json
}

resource "aws_ecs_task_definition" "catalog_load" {
  count = var.run_stage_enabled ? 1 : 0

  family                   = "${var.name}-${var.env}-catalog-load"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 1024
  memory                   = 2048
  execution_role_arn       = aws_iam_role.catalog_load_execution[0].arn
  task_role_arn            = aws_iam_role.catalog_load_task[0].arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }

  # 두 컨테이너가 같이 쓰는 폴더. Fargate 기본 디스크(20GB, 추가 요금 없음)이고 태스크가 끝나면 사라진다
  volume {
    name = "batch"
  }

  container_definitions = jsonencode([
    {
      name       = "fetch"
      image      = var.catalog_load_fetch_image
      essential  = false # 먼저 끝나는 컨테이너. true면 끝나는 순간 태스크 전체가 멈춘다
      entryPoint = ["bash", "-c"]
      command = [join("\n", concat(
        ["set -euo pipefail"],
        [for f in local.catalog_load_files : "aws s3 cp --only-show-errors \"s3://$APP_BUCKET/$BATCH_PREFIX/${f}\" \"/batch/${f}\""],
        ["echo '받기 완료: 파일 ${length(local.catalog_load_files)}개'"],
      ))]

      environment = [
        { name = "APP_BUCKET", value = aws_s3_bucket.app.bucket },
        { name = "AWS_DEFAULT_REGION", value = var.region },
        { name = "BATCH_PREFIX", value = local.catalog_load_prefix },
      ]

      mountPoints = [{ sourceVolume = "batch", containerPath = "/batch", readOnly = false }]

      logConfiguration = {
        logDriver = "awslogs"
        options = {
          awslogs-group         = aws_cloudwatch_log_group.catalog_load[0].name
          awslogs-region        = var.region
          awslogs-stream-prefix = "catalog-load"
        }
      }
    },
    {
      name       = "load"
      image      = var.catalog_load_psql_image
      essential  = true
      user       = "postgres"
      entryPoint = ["bash", "-c"] # 이미지 기본값(DB 서버 띄우기) 대신 psql 스크립트만 돌린다
      command    = [file("${path.module}/catalog_load.sh")]
      dependsOn  = [{ containerName = "fetch", condition = "SUCCESS" }]

      environment = [
        { name = "ACTION", value = "load" },
        { name = "ATTRIBUTE_DICTIONARY_VERSION", value = var.catalog_load_batch.attribute_dictionary_version },
        { name = "BATCH_DIR", value = "/batch" },
        { name = "BATCH_ID", value = var.catalog_load_batch.id },
        { name = "CHECK_SQL", value = file("${path.module}/catalog_load_check.sql") },
        { name = "LOAD_SQL", value = file("${path.module}/catalog_load.sql") },
        { name = "MANIFEST_SHA256", value = var.catalog_load_batch.manifest_sha256 },
        { name = "PGDATABASE", value = aws_db_instance.main[0].db_name },
        { name = "PGHOST", value = aws_db_instance.main[0].address },
        { name = "PGSSLMODE", value = "require" }, # TLS가 아니면 접속하지 않는다
        { name = "PGUSER", value = "catalog_svc" },
        # 검색이 찾는 사전 버전과 같은 값이어야 해서 ecs.tf의 값을 그대로 쓴다
        { name = "SEARCH_DICTIONARY_VERSION", value = local.catalog_search_env.SEARCH_DICTIONARY_VERSION },
        { name = "UNDO_SQL", value = file("${path.module}/catalog_load_undo.sql") },
      ]

      secrets = [{ name = "PGPASSWORD", valueFrom = "${aws_secretsmanager_secret.service["catalog-service"].arn}:DB_PASSWORD::" }]

      mountPoints = [{ sourceVolume = "batch", containerPath = "/batch", readOnly = true }]

      logConfiguration = {
        logDriver = "awslogs"
        options = {
          awslogs-group         = aws_cloudwatch_log_group.catalog_load[0].name
          awslogs-region        = var.region
          awslogs-stream-prefix = "catalog-load"
        }
      }
    },
  ])

  tags = { Service = "catalog-load" }
}
