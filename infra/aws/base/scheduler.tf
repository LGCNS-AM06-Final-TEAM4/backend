# EventBridge Scheduler: 평일 아침 RDS · NAT 인스턴스 켜기 · 저녁 끄기 (사용신청서 "RDS · NAT 시작 · 정지 예약")
# NAT 인스턴스 일정은 ③단계(var.run_stage_enabled)에서 같은 기간 · 같은 방식으로 더한다.
#
# 휴강 · 공휴일을 건너뛰려고 기간(var.operation_periods)마다 일정을 따로 만들고 시작일 · 종료일을 건다.
# cron은 한국시간으로 해석한다 (schedule_expression_timezone). 요금: 월 1,400만 회까지 무료

resource "aws_scheduler_schedule_group" "main" {
  count = var.data_stage_enabled ? 1 : 0

  name = var.name
  tags = { Service = "scheduler" }
}

# Scheduler가 빌려 쓰는 역할: 이 RDS 하나만 켜고 끌 수 있다
data "aws_iam_policy_document" "scheduler_trust" {
  statement {
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["scheduler.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [data.aws_caller_identity.current.account_id]
    }
  }
}

data "aws_caller_identity" "current" {}

resource "aws_iam_role" "scheduler" {
  count = var.data_stage_enabled ? 1 : 0

  name               = "${var.name}-scheduler"
  description        = "EventBridge Scheduler: start/stop RDS (and NAT in stage 3)"
  assume_role_policy = data.aws_iam_policy_document.scheduler_trust.json
  tags               = { Service = "scheduler" }
}

data "aws_iam_policy_document" "scheduler_rds" {
  count = var.data_stage_enabled ? 1 : 0

  statement {
    actions   = ["rds:StartDBInstance", "rds:StopDBInstance"]
    resources = [aws_db_instance.main[0].arn]
  }
}

resource "aws_iam_role_policy" "scheduler_rds" {
  count = var.data_stage_enabled ? 1 : 0

  name   = "rds-start-stop"
  role   = aws_iam_role.scheduler[0].id
  policy = data.aws_iam_policy_document.scheduler_rds[0].json
}

locals {
  # { "20261226" = {start, end}, ... } : 시작일을 키로 써서 기간을 빼거나 넣어도 다른 일정이 다시 만들어지지 않게 한다
  periods = { for p in var.operation_periods : replace(p.start, "-", "") => p }

  rds_actions = {
    start = { cron = var.rds_start_cron, api = "startDBInstance" }
    stop  = { cron = var.rds_stop_cron, api = "stopDBInstance" }
  }

  nat_actions = {
    start = { cron = var.nat_start_cron, api = "startInstances" }
    stop  = { cron = var.nat_stop_cron, api = "stopInstances" }
  }

  rds_schedules = merge([
    for pk, p in local.periods : {
      for ak, a in local.rds_actions : "rds-${ak}-${pk}" => merge(a, p, {
        # AWS는 UTC로 저장하므로 처음부터 UTC로 바꿔 넘긴다 (plan마다 차이가 생기지 않게)
        # 한국 00:00:00 = 전날 15:00:00Z, 한국 23:59:59 = 같은 날 14:59:59Z
        start_utc = timeadd("${p.start}T00:00:00Z", "-9h")
        end_utc   = timeadd("${p.end}T23:59:59Z", "-9h")
      })
    }
  ]...)

  nat_schedules = merge([
    for pk, p in local.periods : {
      for ak, a in local.nat_actions : "nat-${ak}-${pk}" => merge(a, p, {
        start_utc = timeadd("${p.start}T00:00:00Z", "-9h")
        end_utc   = timeadd("${p.end}T23:59:59Z", "-9h")
      })
    }
  ]...)

  # 이미 지난 시작일은 보내지 않는다 (Scheduler가 과거 StartDate를 거부할 수 있어서).
  # 시작일이 없으면 만든 순간부터 cron대로 돈다. 기간 첫날에 apply해도 apply 뒤의 그날 일정(예: 18:10 끄기)은 그대로 실행된다.
  # 1시간 여유: plan을 저장해 두고 조금 늦게 apply해도 그 사이에 시작일이 과거가 되지 않게.
  # 날짜가 지나면 그 일정에 start_date를 지우는 변경이 한 번 생기고, 그 뒤로는 생기지 않는다.
  start_date_cutoff = timeadd(plantimestamp(), "1h")
}

resource "aws_scheduler_schedule" "rds" {
  for_each   = var.data_stage_enabled ? local.rds_schedules : {}
  name       = "${var.name}-${each.key}"
  group_name = aws_scheduler_schedule_group.main[0].name

  schedule_expression          = each.value.cron
  schedule_expression_timezone = "Asia/Seoul"
  start_date                   = timecmp(each.value.start_utc, local.start_date_cutoff) > 0 ? each.value.start_utc : null
  end_date                     = each.value.end_utc

  flexible_time_window {
    mode = "OFF"
  }

  target {
    # 범용 대상: Scheduler가 RDS API를 바로 부른다 (Lambda 필요 없음)
    arn      = "arn:aws:scheduler:::aws-sdk:rds:${each.value.api}"
    role_arn = aws_iam_role.scheduler[0].arn
    input    = jsonencode({ DbInstanceIdentifier = aws_db_instance.main[0].identifier })

    retry_policy {
      maximum_retry_attempts = 3
    }
  }
}

# ---------- ③단계: NAT 인스턴스 켜기 · 끄기 ----------
# ②단계의 Scheduler 역할 · 그룹을 같이 쓴다 (run_stage_enabled는 data_stage_enabled가 켜져 있어야 켤 수 있음)
data "aws_iam_policy_document" "scheduler_nat" {
  count = var.run_stage_enabled ? 1 : 0

  statement {
    actions   = ["ec2:StartInstances", "ec2:StopInstances"]
    resources = [aws_instance.nat[0].arn]
  }
}

resource "aws_iam_role_policy" "scheduler_nat" {
  count = var.run_stage_enabled ? 1 : 0

  name   = "nat-start-stop"
  role   = aws_iam_role.scheduler[0].id
  policy = data.aws_iam_policy_document.scheduler_nat[0].json
}

resource "aws_scheduler_schedule" "nat" {
  for_each   = var.run_stage_enabled ? local.nat_schedules : {}
  name       = "${var.name}-${each.key}"
  group_name = aws_scheduler_schedule_group.main[0].name

  schedule_expression          = each.value.cron
  schedule_expression_timezone = "Asia/Seoul"
  start_date                   = timecmp(each.value.start_utc, local.start_date_cutoff) > 0 ? each.value.start_utc : null
  end_date                     = each.value.end_utc

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = "arn:aws:scheduler:::aws-sdk:ec2:${each.value.api}"
    role_arn = aws_iam_role.scheduler[0].arn
    input    = jsonencode({ InstanceIds = [aws_instance.nat[0].id] })

    retry_policy {
      maximum_retry_attempts = 3
    }
  }
}
