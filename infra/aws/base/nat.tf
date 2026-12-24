# ③단계: NAT 인스턴스 (AWS 구성도 v41 · 사용신청서 v2.11: EC2 t4g.micro 1대 · gp3 8GiB · 공인 IPv4 자동 할당)
#   App 서브넷(ECS 태스크)이 밖(OpenAI · ECR API · Secrets Manager · CloudWatch Logs 등)으로 나갈 때만 거친다.
#   Data 서브넷은 인터넷 경로가 없고, Public 서브넷은 인터넷 게이트웨이를 바로 쓴다.
#   평일 아침에 켜고 저녁에 끈다 (scheduler.tf, RDS와 같은 기간 · 같은 방식).
#
# 공인 IP는 Elastic IP를 쓰지 않고 자동 할당으로 받는다. 끄면 IP가 반납되고(요금 없음) 켜면 새 IP를 받는다.
# App 라우트는 인스턴스의 기본 네트워크 인터페이스(ENI)를 가리킨다. ENI는 정지 · 시작해도 그대로라
# 라우트를 다시 만들 필요가 없다 (꺼져 있는 동안만 경로가 막힘).

# Amazon Linux 2023 arm64 최신 AMI (AWS 공개 파라미터). AMI가 새로 나와도 인스턴스를 다시 만들지 않게 ignore_changes에 둔다
data "aws_ssm_parameter" "nat_ami" {
  count = var.run_stage_enabled ? 1 : 0
  name  = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64"
}

resource "aws_instance" "nat" {
  count = var.run_stage_enabled ? 1 : 0

  ami           = data.aws_ssm_parameter.nat_ami[0].insecure_value
  instance_type = var.nat_instance_type
  subnet_id     = aws_subnet.public[0].id

  associate_public_ip_address = true  # 자동 할당 공인 IPv4 (사용신청서: Elastic IP 아님)
  source_dest_check           = false # 남의 주소로 가는 패킷을 대신 보내려면 꺼야 한다
  vpc_security_group_ids      = [aws_security_group.nat.id]

  # t4g 기본값 unlimited는 CPU 크레딧을 넘겨 쓰면 추가 요금이 나서 standard로 둔다
  credit_specification {
    cpu_credits = "standard"
  }

  # 인스턴스 메타데이터는 IMDSv2만 허용
  metadata_options {
    http_endpoint = "enabled"
    http_tokens   = "required"
  }

  root_block_device {
    volume_type           = "gp3"
    volume_size           = 8
    encrypted             = true
    delete_on_termination = true
    tags                  = { Name = "${var.name}-nat-root", Service = "nat" }
  }

  # 접속용 SSH 키 · 인스턴스 역할은 두지 않는다 (필요하면 별도 승인 후 SSM Session Manager)
  user_data = templatefile("${path.module}/nat_user_data.sh.tftpl", {
    app_subnet_cidrs = var.app_subnet_cidrs
  })

  lifecycle {
    ignore_changes = [ami]
  }

  tags = { Name = "${var.name}-nat", Service = "nat" }
}

# App 서브넷 → 밖: NAT 인스턴스 경유
resource "aws_route" "app_nat" {
  count = var.run_stage_enabled ? 1 : 0

  route_table_id         = aws_route_table.app.id
  destination_cidr_block = "0.0.0.0/0"
  network_interface_id   = aws_instance.nat[0].primary_network_interface_id
}
