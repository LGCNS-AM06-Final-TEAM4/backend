# ③단계: 비공개 ALB 1개 (AWS 구성도 v41 · 사용신청서 v2.11: 상시 969시간)
#   CloudFront VPC Origin의 /api/* 요청만 받아 gateway 태스크(8080)로 넘긴다.
#   Private App 서브넷 2곳(a · c)에 두고 인터넷에서는 닿지 않는다.
#   인증서 · 도메인이 없어서 CloudFront → ALB는 HTTP(80)다. 이 구간은 AWS 내부 비공개 연결이고,
#   사용자 → CloudFront는 HTTPS(CloudFront 기본 인증서)다.

resource "aws_lb" "main" {
  count = var.run_stage_enabled ? 1 : 0

  name               = "${var.name}-alb"
  internal           = true
  load_balancer_type = "application"
  security_groups    = [aws_security_group.alb.id]
  subnets            = aws_subnet.app[*].id

  drop_invalid_header_fields = true # 잘못된 헤더가 붙은 요청은 gateway까지 보내지 않는다
  idle_timeout               = 60
  enable_deletion_protection = false # 정리할 때 apply 한 번으로 지울 수 있게 (RDS와 달리 데이터가 없음)

  # WAF가 답하지 않으면 검사 없이 통과시킨다. 기본값(false)이면 기록만 할 때도 API가 500이 된다
  # 차단(waf_block_enabled)으로 바꿀 때 다시 정한다: 그대로 두면 WAF가 고장 난 동안 공격도 통과하고, false면 API가 멈춘다
  enable_waf_fail_open = var.waf_enabled

  # 접속 로그는 S3 비용 · 설정이 늘어서 켜지 않는다

  tags = { Name = "${var.name}-alb", Service = "alb" }
}

resource "aws_lb_target_group" "gateway" {
  count = var.run_stage_enabled ? 1 : 0

  name        = "${var.name}-gateway"
  port        = var.services["gateway"]
  protocol    = "HTTP"
  target_type = "ip" # Fargate(awsvpc)는 태스크 IP로 등록한다
  vpc_id      = aws_vpc.main.id

  deregistration_delay = 30 # 저녁에 0개로 줄일 때 오래 기다리지 않게

  health_check {
    path                = "/actuator/health"
    matcher             = "200"
    interval            = 15
    timeout             = 5
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }

  tags = { Name = "${var.name}-gateway", Service = "gateway" }
}

resource "aws_lb_listener" "http" {
  count = var.run_stage_enabled ? 1 : 0

  load_balancer_arn = aws_lb.main[0].arn
  port              = 80
  protocol          = "HTTP"

  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.gateway[0].arn
  }

  tags = { Service = "alb" }
}
