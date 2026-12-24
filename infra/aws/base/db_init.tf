# ③단계: RDS 안에 서비스별 스키마 · 계정을 만드는 1회성 ECS 작업 (로컬 infra/local/db/init/01-schemas.sh와 같은 결과)
#
# 여기서는 태스크 정의만 만든다. ECS 서비스가 아니라서 자동으로 실행되지 않고, 사람이 run-task로 한 번 돌린다 (README "DB 계정 만들기").
# 관리자 비밀번호와 서비스 6개의 DB_PASSWORD를 모두 열 수 있는 역할은 이 작업에만 준다. 서비스 역할은 넓히지 않는다.
# 비밀번호는 ECS secrets로만 받는다. 태스크 정의 · tfstate에는 금고 ARN만 남는다.
#
# 이미지: ECR Public의 공식 postgres 복사본을 NAT로 받는다. psql이 들어 있어 새 저장소 · 빌드가 필요 없고, Docker Hub의 받기 횟수 제한도 피한다.

locals {
  # 서비스 → 스키마 (order-service만 이름이 다르다: order는 예약어)
  db_schemas = {
    for svc in local.business_services : svc => svc == "order-service" ? "orders" : trimsuffix(svc, "-service")
  }
}

resource "aws_cloudwatch_log_group" "db_init" {
  count = var.run_stage_enabled ? 1 : 0

  name              = "/ecs/${var.name}-${var.env}/db-init"
  retention_in_days = var.log_retention_days
  tags              = { Service = "db-init" }
}

resource "aws_iam_role" "db_init" {
  count = var.run_stage_enabled ? 1 : 0

  name               = "${var.name}-ecs-exec-db-init"
  description        = "Execution role for the one-off DB init task: read RDS admin and service DB passwords, write own logs"
  assume_role_policy = data.aws_iam_policy_document.ecs_task_execution_trust.json
  tags               = { Service = "db-init" }
}

data "aws_iam_policy_document" "db_init" {
  count = var.run_stage_enabled ? 1 : 0

  statement {
    sid     = "ReadDbPasswords"
    actions = ["secretsmanager:GetSecretValue"]
    resources = concat(
      [aws_db_instance.main[0].master_user_secret[0].secret_arn],
      [for svc in keys(local.db_schemas) : aws_secretsmanager_secret.service[svc].arn],
    )
  }

  statement {
    sid       = "WriteOwnLogs"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${aws_cloudwatch_log_group.db_init[0].arn}:log-stream:*"]
  }
}

resource "aws_iam_role_policy" "db_init" {
  count = var.run_stage_enabled ? 1 : 0

  name   = "execution"
  role   = aws_iam_role.db_init[0].id
  policy = data.aws_iam_policy_document.db_init[0].json
}

resource "aws_ecs_task_definition" "db_init" {
  count = var.run_stage_enabled ? 1 : 0

  family                   = "${var.name}-${var.env}-db-init"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 256
  memory                   = 512
  execution_role_arn       = aws_iam_role.db_init[0].arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }

  container_definitions = jsonencode([{
    name       = "db-init"
    image      = var.db_init_image
    essential  = true
    user       = "postgres"
    entryPoint = ["bash", "-c"] # 이미지 기본값(DB 서버 띄우기) 대신 psql 스크립트만 돌린다
    command    = [file("${path.module}/db_init.sh")]

    environment = [
      { name = "PGDATABASE", value = aws_db_instance.main[0].db_name },
      { name = "PGHOST", value = aws_db_instance.main[0].address },
      { name = "PGSSLMODE", value = "require" }, # TLS가 아니면 접속하지 않는다
      { name = "PGUSER", value = aws_db_instance.main[0].username },
    ]

    secrets = concat(
      [{ name = "PGPASSWORD", valueFrom = "${aws_db_instance.main[0].master_user_secret[0].secret_arn}:password::" }],
      [for svc, schema in local.db_schemas : { name = "${upper(schema)}_DB_PASSWORD", valueFrom = "${aws_secretsmanager_secret.service[svc].arn}:DB_PASSWORD::" }],
    )

    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.db_init[0].name
        awslogs-region        = var.region
        awslogs-stream-prefix = "db-init"
      }
    }
  }])

  tags = { Service = "db-init" }
}
