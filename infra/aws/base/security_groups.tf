# 보안 그룹 (무료). 누가 누구에게 들어갈 수 있는지만 정한다.
#
#   CloudFront VPC Origin ─▶ ALB ─(8080)▶ gateway ─▶ 서비스들 ─▶ RDS(5432) · ElastiCache(6379)
#                                                      └──────▶ NAT 인스턴스 ─▶ OpenAI 등 외부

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

# ---------- ECS 태스크 (공통 서버 3개 + 업무 서비스 6개가 같이 씀) ----------
resource "aws_security_group" "ecs" {
  name        = "${var.name}-ecs"
  description = "ECS tasks: gateway, eureka, config, business services"
  vpc_id      = aws_vpc.main.id
  tags        = { Name = "${var.name}-ecs" }
}

resource "aws_vpc_security_group_ingress_rule" "ecs_from_alb" {
  security_group_id            = aws_security_group.ecs.id
  referenced_security_group_id = aws_security_group.alb.id
  ip_protocol                  = "tcp"
  from_port                    = var.services["gateway"]
  to_port                      = var.services["gateway"]
  description                  = "ALB to gateway"
}

# 서비스끼리 (gateway → 서비스, 서비스 → eureka · config, Feign 호출). 로컬 compose의 같은 네트워크와 같은 역할
resource "aws_vpc_security_group_ingress_rule" "ecs_from_ecs" {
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

# ---------- combination (③단계) ----------
# combination은 TRUST_GATEWAY=true라 X-User-Id 헤더를 그대로 믿는다. 그래서 다른 태스크가 헤더를 꾸며 부르지 못하게
# 공용 그룹(ecs)에서 빼고, "부르는 쪽" 그룹이 붙은 gateway · order에서만 받는다. 보안 그룹은 무료다.
resource "aws_security_group" "combination_client" {
  count = var.run_stage_enabled ? 1 : 0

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
  count = var.run_stage_enabled ? 1 : 0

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

# 공용 그룹에서 빠지면서 끊기는 길을 다시 잇는다: 다른 서비스의 내부 API · RDS · ElastiCache
resource "aws_vpc_security_group_ingress_rule" "ecs_from_combination" {
  count = var.run_stage_enabled ? 1 : 0

  security_group_id            = aws_security_group.ecs.id
  referenced_security_group_id = aws_security_group.combination[0].id
  ip_protocol                  = "tcp"
  from_port                    = min(values(var.services)...)
  to_port                      = max(values(var.services)...)
  description                  = "combination to services (8080-8888)"
}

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
