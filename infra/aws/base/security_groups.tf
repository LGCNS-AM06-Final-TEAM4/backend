# 보안 그룹 (무료). 누가 누구에게 들어갈 수 있는지만 정한다.
#
#   CloudFront VPC Origin ─▶ ALB ─(8080)▶ gateway ─▶ 서비스들 ─▶ RDS(5432) · ElastiCache(6379)
#                                                      └──────▶ NAT 인스턴스 ─▶ OpenAI 등 외부
#
# 모든 서비스에 자기 그룹(gateway, identity-service …)이 있고, combination을 뺀 태스크에는 공용 그룹(ecs)도 붙는다.
#   공용 그룹: 밖으로 나가기, RDS · ElastiCache(Valkey) · platform(eureka · config)에 들어가기
#   자기 그룹: 아래 service_callers에 적힌 서비스가 자기 포트로만 들어온다

locals {
  # 누가 누구를 부르나: 받는 쪽 = [부르는 쪽]. 새 호출을 만들면 받는 쪽 줄에 부르는 쪽 이름만 더한다.
  # 서비스는 gateway가 넣은 X-User-Id를 그대로 믿는다. 그래서 실제로 부르는 서비스만 적는다.
  # eureka · config는 여기에 적지 않는다 (공용 그룹이 붙은 태스크와 combination이 모두 부를 수 있다)
  service_callers = {
    "identity-service"    = ["gateway", "community-service"]
    "catalog-service"     = ["gateway", "order-service", "preference-service", "combination-service"]
    "preference-service"  = ["gateway", "identity-service", "catalog-service"] # combination은 HOUSEHOLD_*_URL을 넣을 때 더한다
    "combination-service" = ["gateway", "order-service"]
    "order-service"       = ["gateway", "combination-service", "community-service"] # community는 피드 게시(3.6.7, 3.6.9)에서 ORD-I02 · I04를 부른다
    "community-service"   = ["gateway", "order-service"]
  }

  service_call_rules = var.run_stage_enabled ? merge([
    for callee, callers in local.service_callers : {
      for caller in callers : "${callee}-from-${caller}" => { callee = callee, caller = caller }
    }
  ]...) : {}

  # 서비스 이름 → 자기 그룹 ID
  service_sg_ids = merge(
    { for svc, sg in aws_security_group.service : svc => sg.id },
    { for sg in aws_security_group.combination : "combination-service" => sg.id },
  )
}

# ---------- ALB ----------
resource "aws_security_group" "alb" {
  name        = "${var.name}-alb"
  description = "Private ALB. Only CloudFront VPC Origin (added in stage 3)"
  vpc_id      = aws_vpc.main.id
  tags        = { Name = "${var.name}-alb" }
}

# ③단계: CloudFront VPC Origin이 만든 보안 그룹에서 오는 요청만 ALB(80)로 받는다.
# 이 보안 그룹은 AWS가 VPC Origin을 만들 때 만든다 (이름 CloudFront-VPCOrigins-Service-SG, 우리가 고치지 않음).
# AWS 문서: 이 방법은 "VPC origin과 서비스 관리 보안 그룹이 만들어진 뒤에만" 할 수 있다.
#   https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/private-content-vpc-origins.html
# 그래서 VPC Origin에 depends_on을 걸어 조회를 apply 중 VPC Origin 생성(배포 완료 대기) 뒤로 미룬다.
# 처음 apply에서 조회가 실패하면(보안 그룹이 아직 없음) 그대로 apply를 한 번 더 하면 된다.
# CloudFront 관리형 접두사 목록(origin-facing)을 쓰는 방법은 한 번에 되지만 우리 배포가 아닌 CloudFront도 통과시킨다.
data "aws_security_group" "cloudfront_vpc_origin" {
  count  = var.run_stage_enabled ? 1 : 0
  vpc_id = aws_vpc.main.id

  filter {
    name   = "group-name"
    values = ["CloudFront-VPCOrigins-Service-SG"]
  }

  depends_on = [aws_cloudfront_vpc_origin.alb]
}

resource "aws_vpc_security_group_ingress_rule" "alb_from_cloudfront" {
  count = var.run_stage_enabled ? 1 : 0

  security_group_id            = aws_security_group.alb.id
  referenced_security_group_id = data.aws_security_group.cloudfront_vpc_origin[0].id
  ip_protocol                  = "tcp"
  from_port                    = 80
  to_port                      = 80
  description                  = "CloudFront VPC Origin to ALB"
}

resource "aws_vpc_security_group_egress_rule" "alb_to_gateway" {
  security_group_id            = aws_security_group.alb.id
  referenced_security_group_id = aws_security_group.ecs.id
  ip_protocol                  = "tcp"
  from_port                    = var.services["gateway"]
  to_port                      = var.services["gateway"]
  description                  = "to gateway"
}

# ---------- ECS 태스크 공용 (combination을 뺀 모든 태스크, DB 계정 만들기 같은 1회성 작업) ----------
resource "aws_security_group" "ecs" {
  name        = "${var.name}-ecs"
  description = "ECS tasks: gateway, eureka, config, business services"
  vpc_id      = aws_vpc.main.id
  tags        = { Name = "${var.name}-ecs" }
}

# 넓은 규칙 1/5: ALB → 공용 그룹의 8080. gateway_from_alb가 대신한다
resource "aws_vpc_security_group_ingress_rule" "ecs_from_alb" {
  count = var.wide_service_rules_enabled ? 1 : 0

  security_group_id            = aws_security_group.ecs.id
  referenced_security_group_id = aws_security_group.alb.id
  ip_protocol                  = "tcp"
  from_port                    = var.services["gateway"]
  to_port                      = var.services["gateway"]
  description                  = "ALB to gateway"
}

# 넓은 규칙 2/5: 공용 그룹끼리 8080~8888을 모두 연다. service_call과 platform_from_ecs가 대신한다
resource "aws_vpc_security_group_ingress_rule" "ecs_from_ecs" {
  count = var.wide_service_rules_enabled ? 1 : 0

  security_group_id            = aws_security_group.ecs.id
  referenced_security_group_id = aws_security_group.ecs.id
  ip_protocol                  = "tcp"
  from_port                    = min(values(var.services)...)
  to_port                      = max(values(var.services)...)
  description                  = "service to service (8080-8888)"
}

# 밖으로: ECR 이미지 받기 · Secrets Manager · CloudWatch Logs · OpenAI (NAT · S3 엔드포인트 경유)
resource "aws_vpc_security_group_egress_rule" "ecs_all" {
  security_group_id = aws_security_group.ecs.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1"
  description       = "outbound via NAT / S3 endpoint"
}

# ---------- 서비스마다 자기 그룹 (③단계). 보안 그룹은 무료다 ----------
resource "aws_security_group" "service" {
  for_each = var.run_stage_enabled ? toset([for svc in keys(local.ecs_services) : svc if svc != "combination-service"]) : []

  name        = "${var.name}-${each.key}"
  description = "${each.key} task. Only from its callers"
  vpc_id      = aws_vpc.main.id
  tags        = { Name = "${var.name}-${each.key}", Service = each.key }
}

# service_callers의 한 쌍마다 규칙 하나: 부르는 쪽 그룹 → 받는 쪽 포트
resource "aws_vpc_security_group_ingress_rule" "service_call" {
  for_each = local.service_call_rules

  security_group_id            = local.service_sg_ids[each.value.callee]
  referenced_security_group_id = local.service_sg_ids[each.value.caller]
  ip_protocol                  = "tcp"
  from_port                    = var.services[each.value.callee]
  to_port                      = var.services[each.value.callee]
  description                  = "${each.value.caller} to ${each.value.callee}"
}

resource "aws_vpc_security_group_ingress_rule" "gateway_from_alb" {
  count = var.run_stage_enabled ? 1 : 0

  security_group_id            = local.service_sg_ids["gateway"]
  referenced_security_group_id = aws_security_group.alb.id
  ip_protocol                  = "tcp"
  from_port                    = var.services["gateway"]
  to_port                      = var.services["gateway"]
  description                  = "ALB to gateway"
}

# eureka · config는 Java 서비스가 모두 부르고, Eureka 등록을 확인하는 1회성 작업도 부른다
resource "aws_vpc_security_group_ingress_rule" "platform_from_ecs" {
  for_each = var.run_stage_enabled ? toset(["eureka-server", "config-server"]) : []

  security_group_id            = local.service_sg_ids["platform"]
  referenced_security_group_id = aws_security_group.ecs.id
  ip_protocol                  = "tcp"
  from_port                    = var.services[each.key]
  to_port                      = var.services[each.key]
  description                  = "ECS tasks to ${each.key}"
}

# combination은 공용 그룹이 없어서 eureka · config로 가는 길을 따로 연다. 없으면 넓은 규칙을 끈 뒤 combination이 뜨지 못한다
resource "aws_vpc_security_group_ingress_rule" "platform_from_combination" {
  for_each = var.run_stage_enabled ? toset(["eureka-server", "config-server"]) : []

  security_group_id            = local.service_sg_ids["platform"]
  referenced_security_group_id = local.service_sg_ids["combination-service"]
  ip_protocol                  = "tcp"
  from_port                    = var.services[each.key]
  to_port                      = var.services[each.key]
  description                  = "combination to ${each.key}"
}

# ---------- combination (③단계) ----------
# 공용 그룹을 붙이지 않는다. 공용 그룹끼리 모두 허용하는 규칙(넓은 규칙 2/5)이 남아 있어서, 붙이면 다른 서비스도 combination을 부를 수 있다.
# RDS · ElastiCache · 밖으로 가는 길은 아래에서, platform으로 가는 길은 위의 platform_from_combination에서 따로 연다.
# 넓은 규칙 3/5 · 4/5: "부르는 쪽" 그룹과 그 규칙. service_call이 대신한다
resource "aws_security_group" "combination_client" {
  count = var.run_stage_enabled && var.wide_service_rules_enabled ? 1 : 0

  name        = "${var.name}-combination-client"
  description = "Attached to tasks that may call combination: gateway, order-service"
  vpc_id      = aws_vpc.main.id
  tags        = { Name = "${var.name}-combination-client", Service = "combination-service" }
}

resource "aws_security_group" "combination" {
  count = var.run_stage_enabled ? 1 : 0

  name        = "${var.name}-combination"
  description = "combination-service task. Only from gateway and order-service"
  vpc_id      = aws_vpc.main.id
  tags        = { Name = "${var.name}-combination", Service = "combination-service" }
}

resource "aws_vpc_security_group_ingress_rule" "combination_from_client" {
  count = var.run_stage_enabled && var.wide_service_rules_enabled ? 1 : 0

  security_group_id            = aws_security_group.combination[0].id
  referenced_security_group_id = aws_security_group.combination_client[0].id
  ip_protocol                  = "tcp"
  from_port                    = var.services["combination-service"]
  to_port                      = var.services["combination-service"]
  description                  = "gateway and order-service to combination"
}

resource "aws_vpc_security_group_egress_rule" "combination_all" {
  count = var.run_stage_enabled ? 1 : 0

  security_group_id = aws_security_group.combination[0].id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1"
  description       = "outbound via NAT / S3 endpoint"
}

# 넓은 규칙 5/5: combination → 공용 그룹의 8080~8888. service_call이 대신한다
resource "aws_vpc_security_group_ingress_rule" "ecs_from_combination" {
  count = var.run_stage_enabled && var.wide_service_rules_enabled ? 1 : 0

  security_group_id            = aws_security_group.ecs.id
  referenced_security_group_id = aws_security_group.combination[0].id
  ip_protocol                  = "tcp"
  from_port                    = min(values(var.services)...)
  to_port                      = max(values(var.services)...)
  description                  = "combination to services (8080-8888)"
}

# 공용 그룹을 붙이지 않아서 RDS · ElastiCache로 가는 길을 따로 연다
resource "aws_vpc_security_group_ingress_rule" "rds_from_combination" {
  count = var.run_stage_enabled ? 1 : 0

  security_group_id            = aws_security_group.rds.id
  referenced_security_group_id = aws_security_group.combination[0].id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
  description                  = "PostgreSQL from combination"
}

resource "aws_vpc_security_group_ingress_rule" "cache_from_combination" {
  count = var.run_stage_enabled ? 1 : 0

  security_group_id            = aws_security_group.cache.id
  referenced_security_group_id = aws_security_group.combination[0].id
  ip_protocol                  = "tcp"
  from_port                    = 6379
  to_port                      = 6379
  description                  = "Redis protocol from combination"
}

# ---------- RDS ----------
resource "aws_security_group" "rds" {
  name        = "${var.name}-rds"
  description = "RDS PostgreSQL. Only from ECS tasks"
  vpc_id      = aws_vpc.main.id
  tags        = { Name = "${var.name}-rds" }
}

resource "aws_vpc_security_group_ingress_rule" "rds_from_ecs" {
  security_group_id            = aws_security_group.rds.id
  referenced_security_group_id = aws_security_group.ecs.id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
  description                  = "PostgreSQL from ECS"
}

# ---------- ElastiCache ----------
resource "aws_security_group" "cache" {
  name        = "${var.name}-cache"
  description = "ElastiCache. Only from ECS tasks"
  vpc_id      = aws_vpc.main.id
  tags        = { Name = "${var.name}-cache" }
}

resource "aws_vpc_security_group_ingress_rule" "cache_from_ecs" {
  security_group_id            = aws_security_group.cache.id
  referenced_security_group_id = aws_security_group.ecs.id
  ip_protocol                  = "tcp"
  from_port                    = 6379
  to_port                      = 6379
  description                  = "Redis protocol from ECS"
}

# ---------- NAT 인스턴스 (인스턴스는 nat.tf, ③단계) ----------
# 밖으로는 HTTPS(443)만 보낸다. OpenAI · 소셜 로그인 · AWS API · 이미지 받기 · NAT 패키지 설치가 모두 443이다.
# VPC 안 통신과 DNS는 NAT를 거치지 않아 영향이 없다. 주소까지 가리지는 못한다 (443으로 나가는 곳은 모두 허용).
resource "aws_security_group" "nat" {
  name        = "${var.name}-nat"
  description = "NAT instance. From private app subnets only"
  vpc_id      = aws_vpc.main.id
  tags        = { Name = "${var.name}-nat" }
}

resource "aws_vpc_security_group_ingress_rule" "nat_from_app" {
  for_each          = toset(var.app_subnet_cidrs)
  security_group_id = aws_security_group.nat.id
  cidr_ipv4         = each.value
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  description       = "HTTPS from private app subnet"
}

resource "aws_vpc_security_group_egress_rule" "nat_all" {
  security_group_id = aws_security_group.nat.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  description       = "HTTPS to internet"
}
