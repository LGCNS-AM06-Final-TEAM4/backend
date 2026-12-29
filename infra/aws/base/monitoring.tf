# 모니터링 (WBS 3.10.3 · AWS 구성도 v41): Prometheus + Grafana를 태스크 1개(1 vCPU / 2GB)로. 기본은 꺼짐 (var.monitoring_enabled)
#   Prometheus·Grafana = 요청 수 · 지연 · 오류 · JVM 메모리 / CloudWatch = 컨테이너 로그와 알림(alarms.tf)
#
# 설정 파일은 이미지에 넣지 않고 환경변수로 넘겨, 뜰 때 /tmp에 파일로 쓴다.
#   공식 이미지를 그대로 쓸 수 있고 ECR 저장소 · S3 권한 · EFS가 필요 없다. 비밀값은 들어 있지 않다.
#   원본은 infra/monitoring이고 로컬 compose와 같이 쓴다. 파일을 고치면 apply로 새 태스크 정의가 생기고 서비스에 바로 걸린다.
#   한도는 태스크 정의 전체 64KB다 (지금 설정 파일은 모두 합쳐 약 9KB).
# 지표는 태스크 안에만 둔다. 태스크를 끄면 사라진다.
#
# 화면 보기: ECS Exec로 내 컴퓨터의 포트를 Grafana(3000)에 연결한다 (README "모니터링과 알림"). 들어오는 규칙은 없다.
#   AWS 권한이 로그인을 대신한다. Grafana는 로그인 없이 보기 전용(Viewer)이고 관리자 계정을 만들지 않는다.

locals {
  monitoring = var.monitoring_enabled

  # 이미지 버전은 로컬과 같은 versions.env 한 곳에서 읽는다
  monitoring_versions = {
    for name in ["PROMETHEUS_VERSION", "GRAFANA_VERSION"] :
    name => regex("(?m)^${name}=(\\S+)$", file("${path.module}/../../local/versions.env"))[0]
  }

  monitoring_dir = "${path.module}/../../monitoring"

  # 로컬 compose 주소 → Cloud Map 주소
  prometheus_config = replace(replace(replace(
    file("${local.monitoring_dir}/prometheus.yml"),
    "eureka-server:${var.services["eureka-server"]}", "${local.platform_host}:${var.services["eureka-server"]}"),
    "config-server:${var.services["config-server"]}", "${local.platform_host}:${var.services["config-server"]}"),
    "combination-service:${var.services["combination-service"]}", trimprefix(local.combination_uri, "http://"),
  )

  # 컨테이너 둘이 태스크 몫(ecs.tf의 ecs_reserved)을 반씩 나눠 쓴다
  monitoring_containers = {
    "prometheus" = {
      image  = "prom/prometheus:v${local.monitoring_versions["PROMETHEUS_VERSION"]}"
      port   = 9090
      health = "wget -q -O /dev/null http://localhost:9090/-/healthy || exit 1"
      env    = { PROMETHEUS_CONFIG = local.prometheus_config }
      script = <<-EOT
        printf '%s' "$PROMETHEUS_CONFIG" > /tmp/prometheus.yml
        exec prometheus --config.file=/tmp/prometheus.yml --storage.tsdb.path=/prometheus --storage.tsdb.retention.time=1d --storage.tsdb.retention.size=2GB
      EOT
    }
    "grafana" = {
      image  = "grafana/grafana:${local.monitoring_versions["GRAFANA_VERSION"]}"
      port   = 3000
      health = "wget -q -O /dev/null http://localhost:3000/api/health || exit 1"
      env = {
        DATASOURCE     = file("${local.monitoring_dir}/grafana/datasource.yml")
        DASHBOARDS     = file("${local.monitoring_dir}/grafana/dashboards.yml")
        DASHBOARD_JSON = jsonencode(jsondecode(file("${local.monitoring_dir}/grafana/yorijori.json")))
        PROMETHEUS_URL = "http://localhost:9090" # 같은 태스크라 localhost로 부른다
        DASHBOARD_DIR  = "/tmp/dashboards"

        GF_PATHS_PROVISIONING                      = "/tmp/provisioning"
        GF_SECURITY_DISABLE_INITIAL_ADMIN_CREATION = "true" # 기본 계정 admin/admin을 만들지 않는다
        GF_AUTH_ANONYMOUS_ENABLED                  = "true" # 로그인 없이 연다. 닿는 길이 ECS Exec뿐이다
        GF_AUTH_ANONYMOUS_ORG_ROLE                 = "Viewer"
        GF_AUTH_DISABLE_LOGIN_FORM                 = "true"
        GF_PLUGINS_PREINSTALL_DISABLED             = "true" # 뜰 때 플러그인을 더 받지 않는다
        GF_ANALYTICS_REPORTING_ENABLED             = "false"
        GF_ANALYTICS_CHECK_FOR_UPDATES             = "false"
      }
      script = <<-EOT
        mkdir -p /tmp/provisioning/datasources /tmp/provisioning/dashboards /tmp/provisioning/plugins /tmp/provisioning/alerting /tmp/dashboards
        printf '%s' "$DATASOURCE" > /tmp/provisioning/datasources/prometheus.yml
        printf '%s' "$DASHBOARDS" > /tmp/provisioning/dashboards/yorijori.yml
        printf '%s' "$DASHBOARD_JSON" > /tmp/dashboards/yorijori.json
        exec /run.sh
      EOT
    }
  }
}

# ---------- 로그 · 실행 역할 (자기 로그 쓰기만. 공개 이미지라 ECR 권한이 없고, 읽는 금고도 없다) ----------
resource "aws_cloudwatch_log_group" "monitoring" {
  count = local.monitoring ? 1 : 0

  name              = "/ecs/${var.name}-${var.env}/monitoring"
  retention_in_days = var.log_retention_days
  tags              = { Service = "monitoring" }
}

resource "aws_iam_role" "monitoring" {
  count = local.monitoring ? 1 : 0

  name               = "${var.name}-ecs-exec-monitoring"
  description        = "ECS task execution role for monitoring: write own logs only"
  assume_role_policy = data.aws_iam_policy_document.ecs_task_execution_trust.json
  tags               = { Service = "monitoring" }
}

data "aws_iam_policy_document" "monitoring" {
  count = local.monitoring ? 1 : 0

  statement {
    sid       = "WriteOwnLogs"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${aws_cloudwatch_log_group.monitoring[0].arn}:log-stream:*"]
  }
}

resource "aws_iam_role_policy" "monitoring" {
  count = local.monitoring ? 1 : 0

  name   = "execution"
  role   = aws_iam_role.monitoring[0].id
  policy = data.aws_iam_policy_document.monitoring[0].json
}

# ---------- 태스크 역할 (ECS Exec가 쓰는 통로만. 다른 AWS 권한은 없다) ----------
resource "aws_iam_role" "monitoring_task" {
  count = local.monitoring ? 1 : 0

  name               = "${var.name}-ecs-task-monitoring"
  description        = "ECS task role for monitoring: ECS Exec channel only"
  assume_role_policy = data.aws_iam_policy_document.ecs_task_execution_trust.json
  tags               = { Service = "monitoring" }
}

data "aws_iam_policy_document" "monitoring_task" {
  count = local.monitoring ? 1 : 0

  statement {
    sid = "EcsExecChannel"
    actions = [
      "ssmmessages:CreateControlChannel",
      "ssmmessages:CreateDataChannel",
      "ssmmessages:OpenControlChannel",
      "ssmmessages:OpenDataChannel",
    ]
    resources = ["*"] # AWS 문서의 ECS Exec 정책과 같다
  }
}

resource "aws_iam_role_policy" "monitoring_task" {
  count = local.monitoring ? 1 : 0

  name   = "ecs-exec"
  role   = aws_iam_role.monitoring_task[0].id
  policy = data.aws_iam_policy_document.monitoring_task[0].json
}

# ---------- 보안 그룹: 나가기만 한다. ECS Exec도 태스크가 밖으로 거는 연결이라 들어오는 규칙이 필요 없다 ----------
resource "aws_security_group" "monitoring" {
  count = local.monitoring ? 1 : 0

  name        = "${var.name}-monitoring"
  description = "Prometheus and Grafana task. No inbound"
  vpc_id      = aws_vpc.main.id
  tags        = { Name = "${var.name}-monitoring", Service = "monitoring" }
}

resource "aws_vpc_security_group_egress_rule" "monitoring_all" {
  count = local.monitoring ? 1 : 0

  security_group_id = aws_security_group.monitoring[0].id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1"
  description       = "scrape targets, image pull and logs via NAT"
}

# eureka · config · Java 서비스와 gateway의 지표 포트(8089)가 모두 이 범위 안이다
resource "aws_vpc_security_group_ingress_rule" "ecs_from_monitoring" {
  count = local.monitoring ? 1 : 0

  security_group_id            = aws_security_group.ecs.id
  referenced_security_group_id = aws_security_group.monitoring[0].id
  ip_protocol                  = "tcp"
  from_port                    = min(values(var.services)...)
  to_port                      = max(values(var.services)...)
  description                  = "Prometheus to services (8080-8888)"
}

resource "aws_vpc_security_group_ingress_rule" "combination_from_monitoring" {
  count = local.monitoring ? 1 : 0

  security_group_id            = aws_security_group.combination[0].id
  referenced_security_group_id = aws_security_group.monitoring[0].id
  ip_protocol                  = "tcp"
  from_port                    = var.services["combination-service"]
  to_port                      = var.services["combination-service"]
  description                  = "Prometheus to combination metrics"
}

# ---------- 태스크 정의 · 서비스 ----------
resource "aws_ecs_task_definition" "monitoring" {
  count = local.monitoring ? 1 : 0

  family                   = "${var.name}-${var.env}-monitoring"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = local.ecs_reserved["monitoring"].cpu
  memory                   = local.ecs_reserved["monitoring"].memory
  execution_role_arn       = aws_iam_role.monitoring[0].arn
  task_role_arn            = aws_iam_role.monitoring_task[0].arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }

  container_definitions = jsonencode([
    for name, c in local.monitoring_containers : {
      name       = name
      image      = c.image
      essential  = true
      cpu        = local.ecs_reserved["monitoring"].cpu / length(local.monitoring_containers)
      memory     = local.ecs_reserved["monitoring"].memory / length(local.monitoring_containers)
      entryPoint = ["sh", "-ec"]
      command    = [c.script]

      linuxParameters = { initProcessEnabled = true } # ECS Exec가 남긴 프로세스를 정리한다 (AWS 권장)

      portMappings = [{ containerPort = c.port, protocol = "tcp" }]
      environment  = [for k in sort(keys(c.env)) : { name = k, value = c.env[k] }]

      healthCheck = {
        command     = ["CMD-SHELL", c.health]
        interval    = 15
        timeout     = 5
        retries     = 5
        startPeriod = 120
      }

      logConfiguration = {
        logDriver = "awslogs"
        options = {
          awslogs-group         = aws_cloudwatch_log_group.monitoring[0].name
          awslogs-region        = var.region
          awslogs-stream-prefix = name
        }
      }
    }
  ])

  lifecycle {
    # infra/monitoring/prometheus.yml의 주소를 바꾸면 위 replace가 조용히 빗나갈 수 있다
    precondition {
      condition     = alltrue([for name in ["eureka-server", "config-server", "combination-service"] : !strcontains(local.prometheus_config, "${name}:${var.services[name]}")])
      error_message = "prometheus.yml에 로컬 주소가 남아 있어요. infra/monitoring/prometheus.yml의 주소와 monitoring.tf의 replace를 맞춰 주세요."
    }
  }

  tags = { Service = "monitoring" }
}

# deploy.yml · morning-up은 이 서비스를 모른다. 태스크 정의는 Terraform이 걸고, 켜는 것은 사람이 한다 (README "모니터링")
resource "aws_ecs_service" "monitoring" {
  count = local.monitoring ? 1 : 0

  name            = "monitoring"
  cluster         = aws_ecs_cluster.main[0].id
  task_definition = aws_ecs_task_definition.monitoring[0].arn
  desired_count   = 0
  launch_type     = "FARGATE"

  # 이 서비스에만 켠다. 업무 서비스와 gateway에는 켜지 않는다
  enable_execute_command = true

  network_configuration {
    subnets          = aws_subnet.app[*].id
    security_groups  = [aws_security_group.monitoring[0].id]
    assign_public_ip = false
  }

  # 바꿀 때 옛 태스크를 먼저 끈다. 승인된 1 vCPU / 2GB를 잠깐도 넘지 않고, 잠시 비어도 서비스에는 영향이 없다
  deployment_minimum_healthy_percent = 0
  deployment_maximum_percent         = 100

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  propagate_tags = "SERVICE"

  lifecycle {
    ignore_changes = [desired_count]
  }

  depends_on = [aws_route.app_nat, aws_iam_role_policy.monitoring, aws_iam_role_policy.monitoring_task]

  tags = { Service = "monitoring" }
}

# ---------- 저녁에 끄기 ----------
# night-down(18:00)은 클러스터에 태스크가 하나라도 남으면 실패로 끝난다. 그래서 그 전에 끈다
resource "aws_iam_role_policy" "scheduler_monitoring" {
  count = local.monitoring ? 1 : 0

  name = "monitoring-scale-down"
  role = aws_iam_role.scheduler_ecs[0].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect   = "Allow"
      Action   = "ecs:UpdateService"
      Resource = aws_ecs_service.monitoring[0].id
    }]
  })
}

resource "aws_scheduler_schedule" "monitoring_stop" {
  count = local.monitoring ? 1 : 0

  name       = "${var.name}-ecs-stop-monitoring"
  group_name = aws_scheduler_schedule_group.main[0].name

  schedule_expression          = var.monitoring_stop_cron
  schedule_expression_timezone = "Asia/Seoul"

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = "arn:aws:scheduler:::aws-sdk:ecs:updateService"
    role_arn = aws_iam_role.scheduler_ecs[0].arn
    input = jsonencode({
      Cluster      = aws_ecs_cluster.main[0].name
      Service      = aws_ecs_service.monitoring[0].name
      DesiredCount = 0
    })

    retry_policy {
      maximum_retry_attempts = 3
    }
  }
}
