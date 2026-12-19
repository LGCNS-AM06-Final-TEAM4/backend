# 보안 그룹 (무료). 누가 누구에게 들어갈 수 있는지만 정한다.
#
#   CloudFront VPC Origin ─▶ ALB ─(8080)▶ gateway ─▶ 서비스들 ─▶ RDS(5432) · ElastiCache(6379)
#                                                      └──────▶ NAT 인스턴스 ─▶ OpenAI 등 외부

# ---------- ALB ----------
# TODO(③단계): CloudFront VPC Origin이 만드는 보안 그룹에서 오는 요청만 허용하는 ingress 추가
resource "aws_security_group" "alb" {
  name        = "${var.name}-alb"
  description = "Private ALB. Only CloudFront VPC Origin (added in stage 3)"
  vpc_id      = aws_vpc.main.id
  tags        = { Name = "${var.name}-alb" }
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

# ---------- NAT 인스턴스 (인스턴스 자체는 ③단계) ----------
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
  ip_protocol       = "-1"
  description       = "from private app subnet"
}

resource "aws_vpc_security_group_egress_rule" "nat_all" {
  security_group_id = aws_security_group.nat.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1"
  description       = "to internet"
}
