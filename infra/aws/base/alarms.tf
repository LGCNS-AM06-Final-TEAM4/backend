# CloudWatch 알림 (기본은 꺼짐, var.alarms_enabled). 문제가 생기면 SNS가 이메일을 보낸다. 모니터링 태스크와 따로 켤 수 있다.
# 요금: 알림이 보는 지표 하나에 월 0.10달러, 계정 전체에서 10개까지 무료. 밤 태스크 알림은 서비스마다 지표를 하나씩 본다.
# 지표가 없으면 정상으로 본다 (treat_missing_data = notBreaching). 저녁에 끄면 지표가 끊기는 것이 정상이라서다.

locals {
  alarms = var.alarms_enabled

  # 켜져 있으면 지표가 나오고 꺼지면 끊기는 성질을 쓴다. ECS는 실행 중인 태스크가 있는 서비스만 CPUUtilization을 보낸다.
  # HOUR · MINUTE은 UTC다. 한국 18:20 = 09:20 UTC, 한국 08:00 = 23:00 UTC. 아침 켜기는 08:33부터라 그 전에 끝낸다
  night_alarms = {
    # night-down 18:00 · 예비 예약 18:05 뒤에도 남은 태스크. 서비스가 아닌 1회성 작업(db-init 등)은 이 지표에 나오지 않는다
    "night-ecs-running" = {
      description = "18:20 KST 이후 ECS 태스크가 남아 있어 요금이 나갑니다. night-down을 실행하고 ECS 콘솔에서 태스크 수를 확인하세요."
      from        = 9 * 60 + 20
      metrics = {
        for svc in concat(keys(local.ecs_services), local.monitoring ? ["monitoring"] : []) :
        replace(svc, "-", "_") => { namespace = "AWS/ECS", dimensions = { ClusterName = "${var.name}-${var.env}", ServiceName = svc } }
      }
    }
    # 18:10에 끄는 RDS · NAT. 꺼 둔 RDS는 7일 뒤 AWS가 다시 켜므로 그것도 잡는다
    "night-rds-nat-running" = {
      description = "18:40 KST 이후 RDS나 NAT 인스턴스가 켜져 있어 요금이 나갑니다. EventBridge Scheduler의 stop 예약을 확인하세요."
      from        = 9 * 60 + 40
      metrics = {
        rds = { namespace = "AWS/RDS", dimensions = { DBInstanceIdentifier = one(aws_db_instance.main[*].identifier) } }
        nat = { namespace = "AWS/EC2", dimensions = { InstanceId = one(aws_instance.nat[*].id) } }
      }
    }
  }

  # 지표 하나를 그대로 보는 알림. periods = 기준을 연속으로 넘어야 하는 5분 구간 수
  metric_alarms = {
    "gateway-5xx" = {
      description = "5분 동안 gateway의 5xx 응답이 10건 이상입니다. gateway와 해당 서비스 로그를 확인하세요."
      namespace   = "AWS/ApplicationELB", metric = "HTTPCode_Target_5XX_Count", stat = "Sum", threshold = 10, periods = 1
      dimensions  = { LoadBalancer = one(aws_lb.main[*].arn_suffix) }
    }
    "gateway-unhealthy" = {
      description = "gateway 태스크가 10분째 헬스체크에 실패합니다. API 전체가 막혔을 수 있습니다."
      namespace   = "AWS/ApplicationELB", metric = "UnHealthyHostCount", stat = "Minimum", threshold = 1, periods = 2
      dimensions  = { LoadBalancer = one(aws_lb.main[*].arn_suffix), TargetGroup = one(aws_lb_target_group.gateway[*].arn_suffix) }
    }
    "rds-cpu" = {
      description = "RDS CPU가 15분째 80% 이상입니다. 느린 쿼리를 확인하세요."
      namespace   = "AWS/RDS", metric = "CPUUtilization", stat = "Average", threshold = 80, periods = 3
      dimensions  = { DBInstanceIdentifier = one(aws_db_instance.main[*].identifier) }
    }
    "rds-storage" = {
      description = "RDS 남은 저장 공간이 3GB 이하입니다. 가득 차면 DB가 멈춥니다."
      namespace   = "AWS/RDS", metric = "FreeStorageSpace", stat = "Minimum", threshold = 3 * 1024 * 1024 * 1024, periods = 1, below = true
      dimensions  = { DBInstanceIdentifier = one(aws_db_instance.main[*].identifier) }
    }
    "cache-memory" = {
      description = "Valkey 메모리를 15분째 80% 이상 씁니다. 가득 차면 이벤트 저장이 실패할 수 있습니다."
      namespace   = "AWS/ElastiCache", metric = "DatabaseMemoryUsagePercentage", stat = "Average", threshold = 80, periods = 3
      dimensions  = { CacheClusterId = local.alarms ? tolist(aws_elasticache_replication_group.main[0].member_clusters)[0] : null }
    }
    "nat-status" = {
      description = "NAT 인스턴스 상태 검사가 10분째 실패합니다. 태스크가 외부(OpenAI, ECR, 금고)에 나가지 못합니다."
      namespace   = "AWS/EC2", metric = "StatusCheckFailed", stat = "Maximum", threshold = 1, periods = 2
      dimensions  = { InstanceId = one(aws_instance.nat[*].id) }
    }
  }
}

resource "aws_sns_topic" "alarms" {
  count = local.alarms ? 1 : 0

  name = "${var.name}-alarms"
  tags = { Service = "alarms" }
}

# 받는 사람은 처음 온 확인 메일의 링크를 눌러야 알림을 받는다
resource "aws_sns_topic_subscription" "alarm_email" {
  count = local.alarms && nonsensitive(var.alarm_email != "") ? 1 : 0

  topic_arn = aws_sns_topic.alarms[0].arn
  protocol  = "email"
  endpoint  = var.alarm_email
}

# 주소 없이 apply하면 알림은 울려도 메일이 가지 않고, 있던 구독은 지워진다
check "alarm_email_is_set" {
  assert {
    condition     = !local.alarms || nonsensitive(var.alarm_email != "")
    error_message = "alarms_enabled가 켜졌는데 alarm_email이 비어 있어 메일이 가지 않아요."
  }
}

resource "aws_cloudwatch_metric_alarm" "night" {
  for_each = { for name, alarm in local.night_alarms : name => alarm if local.alarms }

  alarm_name          = "${var.name}-${each.key}"
  alarm_description   = each.value.description
  comparison_operator = "GreaterThanThreshold"
  threshold           = 0
  evaluation_periods  = 2
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms[0].arn]

  metric_query {
    id          = "leftover"
    label       = "밤에 남은 것"
    expression  = "IF(HOUR(total) * 60 + MINUTE(total) >= ${each.value.from} AND HOUR(total) < 23, total, 0)"
    return_data = true
  }

  metric_query {
    id         = "total"
    expression = "SUM(METRICS())"
  }

  dynamic "metric_query" {
    for_each = each.value.metrics
    content {
      id = "m_${metric_query.key}"
      metric {
        namespace   = metric_query.value.namespace
        metric_name = "CPUUtilization"
        dimensions  = metric_query.value.dimensions
        stat        = "SampleCount" # 값이 0%여도 켜져 있으면 1 이상
        period      = 300
      }
    }
  }

  tags = { Service = "alarms" }
}

resource "aws_cloudwatch_metric_alarm" "metric" {
  for_each = { for name, alarm in local.metric_alarms : name => alarm if local.alarms }

  alarm_name          = "${var.name}-${each.key}"
  alarm_description   = each.value.description
  namespace           = each.value.namespace
  metric_name         = each.value.metric
  dimensions          = each.value.dimensions
  statistic           = each.value.stat
  period              = 300
  evaluation_periods  = each.value.periods
  comparison_operator = lookup(each.value, "below", false) ? "LessThanOrEqualToThreshold" : "GreaterThanOrEqualToThreshold"
  threshold           = each.value.threshold
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms[0].arn]

  tags = { Service = "alarms" }
}
