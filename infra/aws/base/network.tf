# 네트워크 (AWS 구성도 v41 · VPC 10.0.0.0/16, 2개 AZ)
#   Public       : 인터넷 게이트웨이 · NAT 인스턴스 (③단계)
#   Private App  : 비공개 ALB · ECS 태스크. 밖으로 나갈 때 NAT 인스턴스 경유 (③단계, nat.tf)
#   Private Data : RDS · ElastiCache. 인터넷 경로 없음

resource "aws_vpc" "main" {
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true # Cloud Map · VPC 엔드포인트가 DNS 이름을 쓰려면 필요

  tags = { Name = "${var.name}-vpc" }
}

resource "aws_internet_gateway" "main" {
  vpc_id = aws_vpc.main.id
  tags   = { Name = "${var.name}-igw" }
}

# ---------- 서브넷 ----------
resource "aws_subnet" "public" {
  count             = length(var.azs)
  vpc_id            = aws_vpc.main.id
  availability_zone = var.azs[count.index]
  cidr_block        = var.public_subnet_cidrs[count.index]
  # 공인 IP는 필요한 리소스(NAT 인스턴스)에만 직접 붙인다
  map_public_ip_on_launch = false

  tags = { Name = "${var.name}-public-${substr(var.azs[count.index], -1, 1)}", Tier = "public" }
}

resource "aws_subnet" "app" {
  count             = length(var.azs)
  vpc_id            = aws_vpc.main.id
  availability_zone = var.azs[count.index]
  cidr_block        = var.app_subnet_cidrs[count.index]

  tags = { Name = "${var.name}-app-${substr(var.azs[count.index], -1, 1)}", Tier = "app" }
}

resource "aws_subnet" "data" {
  count             = length(var.azs)
  vpc_id            = aws_vpc.main.id
  availability_zone = var.azs[count.index]
  cidr_block        = var.data_subnet_cidrs[count.index]

  tags = { Name = "${var.name}-data-${substr(var.azs[count.index], -1, 1)}", Tier = "data" }
}

# ---------- 라우트 테이블 ----------
resource "aws_route_table" "public" {
  vpc_id = aws_vpc.main.id
  tags   = { Name = "${var.name}-public-rt" }
}

resource "aws_route" "public_internet" {
  route_table_id         = aws_route_table.public.id
  destination_cidr_block = "0.0.0.0/0"
  gateway_id             = aws_internet_gateway.main.id
}

resource "aws_route_table_association" "public" {
  count          = length(var.azs)
  subnet_id      = aws_subnet.public[count.index].id
  route_table_id = aws_route_table.public.id
}

# App: VPC 안 + S3(엔드포인트). ③단계에서 0.0.0.0/0 → NAT 인스턴스 라우트가 더해진다 (nat.tf)
resource "aws_route_table" "app" {
  vpc_id = aws_vpc.main.id
  tags   = { Name = "${var.name}-app-rt" }
}

resource "aws_route_table_association" "app" {
  count          = length(var.azs)
  subnet_id      = aws_subnet.app[count.index].id
  route_table_id = aws_route_table.app.id
}

# Data: VPC 안에서만 통신 (인터넷 경로 없음)
resource "aws_route_table" "data" {
  vpc_id = aws_vpc.main.id
  tags   = { Name = "${var.name}-data-rt" }
}

resource "aws_route_table_association" "data" {
  count          = length(var.azs)
  subnet_id      = aws_subnet.data[count.index].id
  route_table_id = aws_route_table.data.id
}

# ---------- S3 Gateway Endpoint (무료) ----------
# ECR 이미지 레이어(S3에 있음) · 앱 S3 접근을 NAT를 거치지 않고 한다.
# ECR API(ecr.api · ecr.dkr) 호출은 이것과 별개라 NAT를 거친다 (인터페이스 엔드포인트는 시간당 요금이라 안 만듦)
resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.main.id
  service_name      = "com.amazonaws.${var.region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.app.id]

  tags = { Name = "${var.name}-s3-endpoint" }
}

# 기본 보안 그룹은 아무것도 허용하지 않게 비워 둔다 (실수로 쓰는 것 방지)
resource "aws_default_security_group" "default" {
  vpc_id = aws_vpc.main.id
  tags   = { Name = "${var.name}-default-unused" }
}
