# ③단계: ECS Fargate (AWS 구성도 v41 · 사용신청서 v2.11 · 견적 v2.5 배분)
#
#   ECS 서비스 9개 · 컨테이너 11개(combination-worker를 켜면 12개) · 합계 8 vCPU / 16GB (x86, 태스크 1개씩)
#     gateway                      0.5 vCPU / 1GB    컨테이너 1
#     platform (eureka + config)   1   vCPU / 2GB    컨테이너 2  ← 한 서비스 · 한 태스크
#     monitoring (prometheus + grafana) 1 vCPU / 2GB 컨테이너 2  ← monitoring.tf. 기본은 꺼짐(monitoring_enabled), 몫은 항상 합계에 넣음
#     identity · catalog · preference · order · community   각 1 vCPU / 2GB
#     combination (Python)         0.5 vCPU / 1GB    컨테이너 1, worker를 켜면 2 (generation_worker.tf)
#   데이터 적재 Batch(1 vCPU / 2GB, 3시간)는 따로 실행하는 작업이라 catalog_load.tf에 있다.
#
# 처음에는 태스크 0개(desired_count = 0)로 만든다. ECR이 비어 있어도 apply가 멈추지 않는다.
# 태스크 수와 실행 중인 태스크 정의는 GitHub Actions(deploy.yml · 켜고 끄기)가 바꾸므로 Terraform은 무시한다.
#
# 내부 주소(Cloud Map 이름 platform · combination · preference · catalog · order)는 ①단계 cloudmap.tf가 만들고, 여기서는 ECS 서비스를 그 이름에 연결만 한다.

locals {
  run = var.run_stage_enabled

  platform_host   = "${local.cloud_map_names["platform"]}.${local.cloud_map_namespace}"
  combination_uri = "http://${local.cloud_map_names["combination-service"]}.${local.cloud_map_namespace}:${var.services["combination-service"]}"
  preference_uri  = "http://${local.cloud_map_names["preference-service"]}.${local.cloud_map_namespace}:${var.services["preference-service"]}"
  catalog_uri     = "http://${local.cloud_map_names["catalog-service"]}.${local.cloud_map_namespace}:${var.services["catalog-service"]}"
  order_uri       = "http://${local.cloud_map_names["order-service"]}.${local.cloud_map_namespace}:${var.services["order-service"]}"

  # catalog-service의 상품 검색 설정. 사전 버전과 알레르기 코드 45개는 로컬(infra/local/stack.yml)과 같은 값으로 맞춘다.
  # DB의 catalog.dictionary_release에 같은 버전이 PUBLISHED로 있어야 검색이 된다 (없으면 503)
  catalog_search_env = {
    SEARCH_PREFERENCE_URL     = local.preference_uri
    SEARCH_DICTIONARY_VERSION = "ADR-0001-2026-12-18-FINAL"
    SEARCH_ALLERGEN_CODES     = "ALMOND,BEEF,BUCKWHEAT,CASHEW,CELERY,CHICKEN,CINNAMON,COCONUT,CORN,CORN_FLOUR,CRAB,CRUSTACEAN,EGG,FISH,GOAT_MILK,GOAT_MILK_POWDER,HAZELNUT,LUPIN,MACADAMIA,MACKEREL,MILK,MOLLUSC,MUSTARD,NUTS,PEACH,PEANUT,PINE_NUT,PISTACHIO,PORK,RAW_MILK_UNSPECIFIED,SESAME,SHEEP_MILK,SHELLFISH,SHRIMP,SKIM_MILK_POWDER,SOY,SOY_MILK,SQUID,STEVIA,SULFITE,TARO_STEM,TOMATO,WALNUT,WHEAT,WHITE_RICE"
  }

  # 컨테이너 공통값 (업무 Java 서비스 · gateway가 Config Server · Eureka를 쓴다)
  java_platform_env = {
    SPRING_PROFILES_ACTIVE        = "prod" # 로컬은 dev, AWS는 prod 프로필을 쓴다. TODO(team): config 레포에 application-prod.yml 없음
    CONFIG_SERVER_URI             = "http://${local.platform_host}:${var.services["config-server"]}"
    SPRING_CLOUD_CONFIG_FAIL_FAST = "true"
    EUREKA_URI                    = "http://${local.platform_host}:${var.services["eureka-server"]}/eureka/"
    # Fargate 태스크에는 VPC 주소 말고 내부용 주소(169.254.172.x)가 더 붙을 수 있다. 그 주소로 Eureka에 등록되면 아무도 부르지 못한다.
    # 앞 두 자리가 vpc_cidr와 같은 주소만 고르게 한다 (10.0.0.0/16 → "10.0."). VPC는 /16보다 클 수 없어서 앞 두 자리는 늘 같다.
    # eureka-server · config-server는 Eureka에 등록하지 않아 필요 없다
    SPRING_CLOUD_INETUTILS_PREFERREDNETWORKS = "${join(".", slice(split(".", var.vpc_cidr), 0, 2))}."
  }

  # 배포로 사라진 태스크에 요청을 보내고 오래 기다리지 않게 한다. 응답 제한 시간은 넣지 않는다:
  # 업로드하는 시간까지 함께 재서 느린 사진 · 음성 업로드를 끊는다. 응답이 없으면 CloudFront가 30초에 끊는다 (cloudfront.tf)
  gateway_connection_env = {
    SPRING_CLOUD_GATEWAY_SERVER_WEBFLUX_HTTPCLIENT_CONNECTTIMEOUT = "2000" # 밀리초. 기본값은 30초
    EUREKA_CLIENT_REGISTRYFETCHINTERVALSECONDS                    = "5"    # 기본값은 30초
    SPRING_CLOUD_LOADBALANCER_CACHE_TTL                           = "5s"   # 기본값은 35초
  }

  # 지표 주소(/actuator/prometheus)를 연다. gateway가 밖에서 오는 /actuator를 막고, 다른 서비스는 VPC 안에서만 닿는다.
  # SLO는 응답 시간을 세는 구간이다. p95 계산에 쓰고, 기본 구간(약 70개)보다 훨씬 적게 쌓인다
  metrics_env = var.monitoring_enabled ? {
    MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE                = "health,info,prometheus"
    MANAGEMENT_METRICS_DISTRIBUTION_SLO_HTTP_SERVER_REQUESTS = "10ms,25ms,50ms,100ms,250ms,500ms,1s,2500ms,5s,10s"
  } : {}

  # ②단계 주소. run_stage_enabled는 data_stage_enabled가 켜져야만 켤 수 있어서 값이 항상 있다
  data_env = {
    DB_HOST    = one(aws_db_instance.main[*].address)
    REDIS_HOST = one(aws_elasticache_replication_group.main[*].primary_endpoint_address)
  }

  # Java 업무 서비스 공통
  java_business_env = {
    REDIS_SSL_ENABLED = "true" # ElastiCache는 TLS 필수 (data.tf transit_encryption_mode = required)
    # DB나 Valkey가 끊겨도 상태 확인은 정상으로 답한다. 태스크를 바꿔도 낫지 않는데 5개가 한꺼번에 교체되기 때문이다.
    # DB에 접속하지 못하는 배포는 시작할 때 Flyway에서 걸러진다. Valkey 주소나 비밀번호가 틀린 것은 걸러지지 않는다
    MANAGEMENT_HEALTH_DB_ENABLED    = "false"
    MANAGEMENT_HEALTH_REDIS_ENABLED = "false"
    # DB 연결이 모두 쓰일 때 기다리는 시간 (밀리초). 앱 설정은 30초다
    SPRING_DATASOURCE_HIKARI_CONNECTIONTIMEOUT = "3000"
  }

  java_business = ["identity-service", "catalog-service", "preference-service", "order-service", "community-service"]

  # 금고 키 → ECS secrets. 키가 금고 JSON에 없으면 태스크가 시작하지 못하므로 Terraform이 넣는 키만 쓴다
  # (DB_PASSWORD · REDIS_PASSWORD · JWT_SECRET · INTERNAL_API_KEY · SEARCH_TOKEN_KEY).
  # 예외는 identity의 GOOGLE_CLIENT_ID · GOOGLE_CLIENT_SECRET이다. 없으면 어차피 기동하지 못해서 연결해 두고 사람이 금고에 넣는다.
  # OPENAI_API_KEY도 사람이 넣는다. combination_llm_mode = "live"일 때만 연결한다 (아래 combination_llm).
  # CLOUDFLARE_*는 부르는 코드가 아직 없어 연결하지 않는다
  secret_ref = {
    redis        = { name = "REDIS_PASSWORD", arn = aws_secretsmanager_secret.common.arn }
    jwt          = { name = "JWT_SECRET", arn = aws_secretsmanager_secret.jwt.arn }
    internal_api = { name = "INTERNAL_API_KEY", arn = aws_secretsmanager_secret.internal_api.arn }
  }

  # combination의 OpenAI 연결. mock이면 아무것도 넣지 않는다 (코드 기본값이 mock이고, 금고에 키가 없어도 뜬다)
  combination_llm = {
    env = { for k, v in {
      LLM_MODE = "live"
      # ai_call_log의 비용 계산용. gpt-5.4-mini 100만 토큰당 달러. 모델을 바꾸면 같이 고친다
      EXTRACT_INPUT_USD_PER_MILLION  = "0.75"
      EXTRACT_OUTPUT_USD_PER_MILLION = "4.5"
    } : k => v if var.combination_llm_mode == "live" }
    secrets = [for s in [
      { name = "OPENAI_API_KEY", arn = aws_secretsmanager_secret.service["combination-service"].arn },
    ] : s if var.combination_llm_mode == "live"]
  }

  # 서비스 하나만 쓰는 비밀값. 자기 금고(yorijori/dev/<서비스>)에서 읽는다
  own_secret_keys = {
    "identity-service" = ["GOOGLE_CLIENT_ID", "GOOGLE_CLIENT_SECRET"]
    "catalog-service"  = ["SEARCH_TOKEN_KEY"]
  }

  # 이미지를 같이 쓰는 컨테이너 { 컨테이너 = ECR 저장소 }. deploy.yml에도 같은 짝이 있다
  container_image = { "combination-worker" = "combination-service" }

  # 컨테이너 정의 재료. 컨테이너 이름 = ECR 저장소 이름(var.services 키). 예외는 위의 container_image
  containers = merge(
    {
      "gateway" = {
        env = merge(local.java_platform_env, {
          # 도메인이 없어 CloudFront 기본 주소를 그대로 쓴다. TODO(team): 도메인을 정하면 바꾼다
          CORS_ALLOWED_ORIGINS    = local.run ? "https://${aws_cloudfront_distribution.main[0].domain_name}" : ""
          COMBINATION_SERVICE_URI = "lb://combination-service"
          }, local.gateway_connection_env, local.metrics_env,
          # 8080의 /actuator는 막혀 있어 지표만 따로 여는 포트. infra/monitoring/prometheus.yml과 같은 값
          var.monitoring_enabled ? { GATEWAY_METRICS_PORT = "8089" } : {},
        )
        secrets = [local.secret_ref.jwt] # 없으면 기동 실패. INTERNAL_API_KEY는 넘기지 않는다 (밖의 요청을 받는 곳이라)
        health  = "curl -fsS http://localhost:${var.services["gateway"]}/actuator/health || exit 1"
      }
      "eureka-server" = {
        env = merge({
          # 로컬은 false. AWS에서는 true로 켜라고 eureka-server/application.yml에 적혀 있다
          EUREKA_SELF_PRESERVATION = "true"
          # 바뀐 목록을 3초 안에 내준다 (밀리초). 기본값은 30초
          EUREKA_SERVER_RESPONSECACHEUPDATEINTERVALMS = "3000"
        }, local.metrics_env)
        secrets = []
        health  = "curl -fsS http://localhost:${var.services["eureka-server"]}/actuator/health || exit 1"
      }
      "config-server" = {
        # AWS에서는 GitHub의 config 레포(공개)를 읽는다. 로컬은 native
        env = merge({
          CONFIG_SERVER_PROFILE = "git"
          # 뜰 때 레포를 먼저 받는다. healthy가 되면 바로 설정을 줄 수 있다 (안 켜면 첫 요청이 약 11초)
          SPRING_CLOUD_CONFIG_SERVER_GIT_CLONE_ON_START = "true"
          # 헬스체크가 매번 GitHub에 다녀오지 않게 한다. 5초를 넘기면 같은 태스크의 eureka까지 다시 뜬다
          SPRING_CLOUD_CONFIG_SERVER_HEALTH_ENABLED = "false"
        }, local.metrics_env)
        secrets = []
        health  = "curl -fsS http://localhost:${var.services["config-server"]}/actuator/health || exit 1"
      }
      "combination-service" = {
        env = merge(local.data_env, {
          REDIS_SSL               = "true" # Python 쪽 이름 (Java는 REDIS_SSL_ENABLED)
          SPRING_PROFILES_ACTIVE  = "prod"
          CONFIG_SERVER_URI       = "http://${local.platform_host}:${var.services["config-server"]}"
          CONFIG_SERVER_FAIL_FAST = "true"
          EUREKA_CLIENT_ENABLED   = "true"
          EUREKA_URI              = "http://${local.platform_host}:${var.services["eureka-server"]}/eureka/"
          # gateway가 넣은 X-User-Id를 믿는다. 이 포트는 gateway · order만 부를 수 있다 (security_groups.tf).
          TRUST_GATEWAY          = "true"
          CATALOG_SERVICE_URL    = local.catalog_uri
          ORDER_SERVICE_URL      = local.order_uri
          PREFERENCE_SERVICE_URL = local.preference_uri
        }, local.combination_llm.env, local.image_upload_env, local.generation_data_env)
        secrets = concat([
          { name = "DB_PASSWORD", arn = aws_secretsmanager_secret.service["combination-service"].arn },
          local.secret_ref.redis,
          local.secret_ref.internal_api,
        ], local.combination_llm.secrets)
        health = "python -c \"import urllib.request; urllib.request.urlopen('http://localhost:${var.services["combination-service"]}/actuator/health', timeout=2)\" || exit 1"
      }
      # 포트와 상태 확인이 없다. 켜졌을 때만 태스크에 들어간다 (generation_worker.tf)
      "combination-worker" = merge(local.generation_worker_container, { health = null })
    },
    {
      for svc in local.java_business : svc => {
        env = merge(
          local.java_platform_env,
          local.metrics_env,
          local.data_env,
          local.java_business_env,
          # order-service는 이 값이 없으면 기동하지 않는다
          svc == "order-service" ? { COMBINATION_SERVICE_URI = local.combination_uri } : {},
          svc == "catalog-service" ? local.catalog_search_env : {},
          svc == "community-service" ? local.photo_env : {},
          svc == "identity-service" ? local.profile_image_env : {},
          svc == "preference-service" ? local.preference_home_env : {},
          lookup(var.service_extra_env, svc, {}), # 값이 정해지면 variables.tf에 적는다
        )
        secrets = concat(
          [
            { name = "DB_PASSWORD", arn = aws_secretsmanager_secret.service[svc].arn },
            local.secret_ref.redis,
            local.secret_ref.internal_api, # Java 5개 모두 내부 API를 받거나 부를 때 읽는다
          ],
          # JWT 금고는 identity-service와 gateway만 연다
          svc == "identity-service" ? [local.secret_ref.jwt] : [],
          [for key in lookup(local.own_secret_keys, svc, []) : { name = key, arn = aws_secretsmanager_secret.service[svc].arn }],
        )
        health = "curl -fsS http://localhost:${var.services[svc]}/actuator/health || exit 1"
      }
    },
  )

  # ECS 서비스(= 태스크 정의 하나). cpu 단위 1024 = 1 vCPU, memory 단위 MiB
  ecs_services = merge(
    {
      "gateway"             = { cpu = 512, memory = 1024, containers = ["gateway"] }
      "platform"            = { cpu = 1024, memory = 2048, containers = ["eureka-server", "config-server"] }
      "combination-service" = { cpu = 512, memory = 1024, containers = concat(["combination-service"], local.generation_worker ? ["combination-worker"] : []) }
    },
    { for svc in local.java_business : svc => { cpu = 1024, memory = 2048, containers = [svc] } },
  )

  # 컨테이너가 둘인 태스크(platform, worker를 켠 combination)는 컨테이너마다 몫을 나눈다
  container_cpu = merge(
    { "eureka-server" = 512, "config-server" = 512 },
    local.generation_worker ? { "combination-service" = 384, "combination-worker" = 128 } : {},
  )
  container_memory = merge(
    { "eureka-server" = 1024, "config-server" = 1024 },
    local.generation_worker ? { "combination-service" = 640, "combination-worker" = 384 } : {},
  )

  # 끄더라도 합계에 넣는 몫 (monitoring.tf)
  ecs_reserved = {
    "monitoring" = { cpu = 1024, memory = 2048, containers = 2 }
  }

  ecs_total = {
    services   = length(local.ecs_services) + length(local.ecs_reserved)
    containers = sum([for s in local.ecs_services : length(s.containers)]) + sum([for r in local.ecs_reserved : r.containers])
    vcpu       = (sum([for s in local.ecs_services : s.cpu]) + sum([for r in local.ecs_reserved : r.cpu])) / 1024
    memory_gb  = (sum([for s in local.ecs_services : s.memory]) + sum([for r in local.ecs_reserved : r.memory])) / 1024
  }

  # 모든 서비스에 자기 그룹이 있다. 공용 그룹은 combination에만 붙이지 않는다 (이유는 security_groups.tf의 combination 절).
  # 누가 누구를 부르는지는 security_groups.tf의 service_callers
  ecs_security_groups = {
    for svc in keys(local.ecs_services) : svc => concat(
      svc == "combination-service" ? [] : [aws_security_group.ecs.id],
      [for name, id in local.service_sg_ids : id if name == svc],
    )
  }

  # 서비스별로 열 수 있는 금고 (실행 역할 권한)
  ecs_service_secrets = {
    for svc, s in local.ecs_services : svc => distinct(flatten([
      for c in s.containers : [for sec in local.containers[c].secrets : sec.arn]
    ]))
  }
}

# 정한 합계(서비스 9 · 컨테이너 12 · 8 vCPU · 16GB)를 넘지 않는지 plan 때 확인한다.
# 사용신청서 v2.11의 컨테이너는 11개이고, 여기에 combination-worker 하나를 더했다. vCPU와 메모리는 신청서 그대로다
check "ecs_capacity_within_application" {
  assert {
    condition     = local.ecs_total.services <= 9 && local.ecs_total.containers <= 12 && local.ecs_total.vcpu <= 8 && local.ecs_total.memory_gb <= 16
    error_message = "ECS 사양이 정한 합계(서비스 9 · 컨테이너 12 · 8 vCPU · 16GB)를 넘어요."
  }
}

# ---------- 클러스터 ----------
resource "aws_ecs_cluster" "main" {
  count = local.run ? 1 : 0
  name  = "${var.name}-${var.env}"

  # Container Insights는 유료라 끈다 (사용신청서에 없음)
  setting {
    name  = "containerInsights"
    value = "disabled"
  }

  tags = { Service = "ecs" }
}

# ---------- 로그 (서비스마다 그룹 하나, 보관 기간 제한) ----------
resource "aws_cloudwatch_log_group" "ecs" {
  for_each = local.run ? local.ecs_services : {}

  name              = "/ecs/${var.name}-${var.env}/${each.key}"
  retention_in_days = var.log_retention_days
  tags              = { Service = each.key }
}

# ---------- 실행 역할 (서비스마다 따로) ----------
# ECS가 태스크를 띄울 때 쓰는 역할: 자기 ECR 저장소에서 이미지 받기, 자기 로그 그룹에 쓰기, 자기 금고 읽기.
# 서비스마다 나눠서 JWT 금고는 identity-service · gateway만, DB 비밀번호 금고는 그 서비스만 열 수 있게 한다.
# 앱 코드가 AWS API를 부르는 태스크 역할(task role)은 ECS 서비스 중 combination-service(image_upload.tf) · community-service(photo_upload.tf) · identity-service(profile_image.tf)만 있다.
data "aws_iam_policy_document" "ecs_task_execution_trust" {
  statement {
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [data.aws_caller_identity.current.account_id]
    }
  }
}

resource "aws_iam_role" "ecs_execution" {
  for_each = local.run ? local.ecs_services : {}

  name               = "${var.name}-ecs-exec-${each.key}"
  description        = "ECS task execution role for ${each.key}: pull own image, write own logs, read own secrets"
  assume_role_policy = data.aws_iam_policy_document.ecs_task_execution_trust.json
  tags               = { Service = each.key }
}

data "aws_iam_policy_document" "ecs_execution" {
  for_each = local.run ? local.ecs_services : {}

  statement {
    sid       = "EcrLogin"
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"] # 이 API는 리소스를 지정할 수 없음
  }

  statement {
    sid       = "EcrPullOwnImage"
    actions   = ["ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"]
    resources = distinct([for c in each.value.containers : aws_ecr_repository.service[lookup(local.container_image, c, c)].arn])
  }

  statement {
    sid       = "WriteOwnLogs"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${aws_cloudwatch_log_group.ecs[each.key].arn}:log-stream:*"]
  }

  dynamic "statement" {
    for_each = length(local.ecs_service_secrets[each.key]) > 0 ? [1] : []
    content {
      sid       = "ReadOwnSecrets"
      actions   = ["secretsmanager:GetSecretValue"]
      resources = local.ecs_service_secrets[each.key]
    }
  }
}

resource "aws_iam_role_policy" "ecs_execution" {
  for_each = local.run ? local.ecs_services : {}

  name   = "execution"
  role   = aws_iam_role.ecs_execution[each.key].id
  policy = data.aws_iam_policy_document.ecs_execution[each.key].json
}

# ---------- 태스크 정의 ----------
# 이미지 태그는 ECR에 없는 bootstrap이다. deploy.yml이 이 정의를 복사해 이미지만 바꾼 새 리비전을 등록하고 서비스에 건다.
# Terraform이 환경변수를 바꾸면 새 리비전이 생기지만, 서비스에는 다음 deploy.yml 실행 때 반영된다 (서비스는 task_definition 무시).
resource "aws_ecs_task_definition" "service" {
  for_each = local.run ? local.ecs_services : {}

  family                   = "${var.name}-${var.env}-${each.key}"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = each.value.cpu
  memory                   = each.value.memory
  execution_role_arn       = aws_iam_role.ecs_execution[each.key].arn
  task_role_arn = lookup({
    "combination-service" = one(aws_iam_role.combination_task[*].arn)
    "community-service"   = one(aws_iam_role.community_task[*].arn)
    "identity-service"    = one(aws_iam_role.identity_task[*].arn)
    "preference-service"  = one(aws_iam_role.preference_task[*].arn)
  }, each.key, null)

  # 이미지를 GitHub의 x86 러너에서 만들고, 사용신청서 금액도 x86 Fargate 단가 기준
  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }

  container_definitions = jsonencode([
    for name in each.value.containers : merge(
      {
        name      = name
        image     = "${aws_ecr_repository.service[lookup(local.container_image, name, name)].repository_url}:${var.ecs_bootstrap_image_tag}"
        essential = name != "combination-worker" # worker가 꺼져도 API는 계속 돈다

        environment = [for k in sort(keys(local.containers[name].env)) : { name = k, value = local.containers[name].env[k] }]
        secrets     = [for s in local.containers[name].secrets : { name = s.name, valueFrom = "${s.arn}:${s.name}::" }]

        logConfiguration = {
          logDriver = "awslogs"
          options = {
            awslogs-group         = aws_cloudwatch_log_group.ecs[each.key].name
            awslogs-region        = var.region
            awslogs-stream-prefix = name
          }
        }

        stopTimeout = 30
      },
      name == "combination-worker" ? null : {
        portMappings = [{ containerPort = var.services[name], protocol = "tcp" }]
        healthCheck = {
          command     = ["CMD-SHELL", local.containers[name].health]
          interval    = 15
          timeout     = 5
          retries     = 5
          startPeriod = 120 # 로컬 측정(0.5 vCPU): Java 26~53초, config-server는 레포 받기까지 39초
        }
      },
      # 포트가 없는 worker. 꺼지면 ECS가 이 컨테이너만 다시 켠다 (켜지고 60초 안에 꺼지면 다시 켜지 않는다)
      name != "combination-worker" ? null : {
        command         = local.containers[name].command
        restartPolicy   = { enabled = true, restartAttemptPeriod = 60 }
        linuxParameters = { initProcessEnabled = true } # 종료 신호를 python에 전달한다. 없으면 30초를 기다렸다 강제로 꺼진다
      },
      # 컨테이너가 둘인 태스크만 컨테이너별 cpu · memory를 적는다
      { for k, v in { cpu = lookup(local.container_cpu, name, null), memory = lookup(local.container_memory, name, null) } : k => v if v != null },
      { for c, start in local.container_entry_point : "entryPoint" => start if c == name },
    )
  ])

  tags = { Service = each.key }
}

# ---------- 서비스 ----------
resource "aws_ecs_service" "service" {
  for_each = local.run ? local.ecs_services : {}

  name            = each.key
  cluster         = aws_ecs_cluster.main[0].id
  task_definition = aws_ecs_task_definition.service[each.key].arn
  desired_count   = 0 # 처음에는 0개. 아침 · 저녁 켜고 끄기는 scheduler.tf와 GitHub Actions
  launch_type     = "FARGATE"

  network_configuration {
    subnets          = aws_subnet.app[*].id
    security_groups  = local.ecs_security_groups[each.key]
    assign_public_ip = false # 밖으로는 NAT 인스턴스 경유
  }

  # 배포하는 동안만 새 태스크를 하나 더 띄우고, 준비되면 옛 태스크를 끈다 (그동안 태스크 요금 2배)
  # platform도 같다: 먼저 끄면 Config Server가 없는 동안 뜨는 Java 서비스가 종료된다. Eureka 목록은 어느 쪽이든 잠깐 빈다 (README)
  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200

  # 새 태스크가 계속 못 뜨면 마지막으로 성공한 배포로 되돌린다
  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  propagate_tags = "SERVICE"

  dynamic "load_balancer" {
    for_each = each.key == "gateway" ? [1] : []
    content {
      target_group_arn = aws_lb_target_group.gateway[0].arn
      container_name   = "gateway"
      container_port   = var.services["gateway"]
    }
  }

  health_check_grace_period_seconds = each.key == "gateway" ? 180 : null

  dynamic "service_registries" {
    for_each = contains(keys(local.cloud_map_names), each.key) ? [1] : []
    content {
      registry_arn = aws_service_discovery_service.main[each.key].arn
    }
  }

  lifecycle {
    # 태스크 수: 아침 · 저녁 켜고 끄기, 태스크 정의: deploy.yml이 새 리비전을 건다
    ignore_changes = [desired_count, task_definition]
  }

  # 태스크가 밖(ECR API · Secrets Manager · 로그)으로 나갈 경로와 서로 부를 규칙이 먼저 있어야 한다
  depends_on = [
    aws_route.app_nat, aws_lb_listener.http, aws_iam_role_policy.ecs_execution,
    aws_vpc_security_group_ingress_rule.service_call,
    aws_vpc_security_group_ingress_rule.gateway_from_alb,
    aws_vpc_security_group_ingress_rule.platform_from_ecs,
    aws_vpc_security_group_ingress_rule.platform_from_combination,
  ]

  tags = { Service = each.key }
}
