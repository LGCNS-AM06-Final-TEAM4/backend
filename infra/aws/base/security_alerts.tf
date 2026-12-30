# GuardDuty와 Access Analyzer가 찾은 것을 이메일로 알린다. CloudWatch 알림과 같은 SNS 주제를 쓴다 (alarms.tf)
#
# 따로 켜는 스위치는 없다. alarms_enabled와 아래 서비스 스위치가 둘 다 켜졌을 때만 생긴다 (기본은 모두 꺼짐)
#   guardduty_enabled       → GuardDuty 결과 중 심각도 보통(4) 이상
#   access_analyzer_enabled → 계정 밖에서 접근할 수 있다고 새로 찾은 것
#
# 요금: AWS 서비스가 보내는 이벤트를 규칙으로 받는 것은 무료. 이메일은 SNS 무료 1,000건에 함께 센다

# 메일에는 형식이 정해진 값(종류, 심각도, 시각, ARN)만 넣는다. EventBridge는 값을 그대로 끼워 넣어서,
# 제목이나 설명 같은 자유로운 글에 줄바꿈 문자가 있으면 이벤트를 거부하고 메일을 보내지 않는다
# https://docs.aws.amazon.com/guardduty/latest/ug/guardduty_findings_eventbridge.html
locals {
  security_alerts = {
    for name, alert in {
      "guardduty" = {
        enabled     = var.guardduty_enabled
        description = "GuardDuty findings, medium severity or higher"
        pattern = {
          source      = ["aws.guardduty"]
          detail-type = ["GuardDuty Finding"]
          detail = {
            severity = [{ numeric = [">=", 4] }]
            service  = { archived = [false] } # 콘솔에서 보관한 것은 다시 알리지 않는다
          }
        }
        paths = { type = "$.detail.type", severity = "$.detail.severity", time = "$.time" }
        lines = [
          "[요리조리] GuardDuty가 수상한 움직임을 찾았어요.",
          "종류: <type>",
          "심각도: <severity> (4 이상 보통, 7 이상 높음, 9 이상 매우 높음)",
          "시각(UTC): <time>",
          "무슨 일인지는 GuardDuty 콘솔(서울)의 결과에서 확인하세요.",
        ]
      }
      "access-analyzer" = {
        enabled     = var.access_analyzer_enabled
        description = "New external access findings from IAM Access Analyzer"
        pattern = {
          source      = ["aws.access-analyzer"]
          detail-type = ["Access Analyzer Finding"]
          detail      = { status = ["ACTIVE"], isDeleted = [false] } # 해결했거나 보관한 것은 알리지 않는다
        }
        paths = { type = "$.detail.resourceType", resource = "$.detail.resource", public = "$.detail.isPublic", time = "$.time" }
        lines = [
          "[요리조리] 계정 밖에서 접근할 수 있는 리소스를 찾았어요.",
          "종류: <type>",
          "리소스: <resource>",
          "누구나 접근 가능: <public>",
          "시각(UTC): <time>",
          "IAM 콘솔(서울)의 Access Analyzer에서 확인하세요. 일부러 연 것이면 보관하세요.",
        ]
      }
    } : name => alert if local.alarms && alert.enabled
  }
}

resource "aws_cloudwatch_event_rule" "security" {
  for_each = local.security_alerts

  name          = "${var.name}-${each.key}"
  description   = each.value.description
  event_pattern = jsonencode(each.value.pattern)
  tags          = { Service = "alarms" }
}

resource "aws_cloudwatch_event_target" "security" {
  for_each = local.security_alerts

  rule     = aws_cloudwatch_event_rule.security[each.key].name
  arn      = aws_sns_topic.alarms[0].arn
  role_arn = aws_iam_role.security_alerts[0].arn

  input_transformer {
    input_paths    = each.value.paths
    input_template = join("\n", [for line in each.value.lines : "\"${line}\""]) # 여러 줄 글은 줄마다 따옴표로 감싼다
  }
}

# EventBridge가 이 주제에 보낼 때 쓰는 역할.
# SNS 주제 정책에 적으면 기본 정책을 통째로 바꾸게 되어 CloudWatch 알림까지 막힐 수 있어서 역할로 준다
data "aws_iam_policy_document" "security_alerts_trust" {
  statement {
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["events.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [data.aws_caller_identity.current.account_id]
    }
  }
}

resource "aws_iam_role" "security_alerts" {
  count = length(local.security_alerts) > 0 ? 1 : 0

  name               = "${var.name}-security-alerts"
  description        = "EventBridge publishes security findings to the alarms topic"
  assume_role_policy = data.aws_iam_policy_document.security_alerts_trust.json
  tags               = { Service = "alarms" }
}

resource "aws_iam_role_policy" "security_alerts" {
  count = length(local.security_alerts) > 0 ? 1 : 0

  name = "publish-alarms-topic"
  role = aws_iam_role.security_alerts[0].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect   = "Allow"
      Action   = "sns:Publish"
      Resource = aws_sns_topic.alarms[0].arn
    }]
  })
}
