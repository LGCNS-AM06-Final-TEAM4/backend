# GuardDuty와 IAM Access Analyzer. 스위치가 켜졌을 때만 만든다. 둘 다 서울 리전만 본다

# ---------- GuardDuty: 계정 활동 · 네트워크 · DNS 기록에서 수상한 움직임을 찾는다 ----------
# 리전마다 하나만 만들 수 있다. 이 계정은 조직에 속해 있어서 운영자가 먼저 켜 두었다면 apply가 실패한다
resource "aws_guardduty_detector" "main" {
  count = var.guardduty_enabled ? 1 : 0

  enable = true
  tags   = { Service = "guardduty" }
}

# 추가 요금이 붙는 보호 기능은 모두 끈다. API로 만들면 Runtime 말고는 자동으로 켜져서 하나씩 꺼야 한다
# EKS_RUNTIME_MONITORING은 RUNTIME_MONITORING과 같이 적으면 오류라 뺀다 (RUNTIME_MONITORING이 EKS를 포함)
# AI_ANALYST는 직접 눌러야 도는 미리보기 기능이고 서울에 없어서 뺀다 (2026-12-29 확인)
resource "aws_guardduty_detector_feature" "disabled" {
  for_each = var.guardduty_enabled ? toset([
    "S3_DATA_EVENTS",
    "EKS_AUDIT_LOGS",
    "EBS_MALWARE_PROTECTION",
    "RDS_LOGIN_EVENTS",
    "LAMBDA_NETWORK_LOGS",
    "RUNTIME_MONITORING",
    "AI_PROTECTION",
  ]) : toset([])

  detector_id = aws_guardduty_detector.main[0].id
  name        = each.key
  status      = "DISABLED"
}

# ---------- IAM Access Analyzer: 계정 밖에서 접근할 수 있는 역할 · 버킷 · 금고를 찾는다 ----------
# ACCOUNT = 외부 접근 분석기(무료). 유료인 미사용(ACCOUNT_UNUSED_ACCESS) · 내부(ACCOUNT_INTERNAL_ACCESS) 분석기는 만들지 않는다
resource "aws_accessanalyzer_analyzer" "external" {
  count = var.access_analyzer_enabled ? 1 : 0

  analyzer_name = "${var.name}-external-access"
  type          = "ACCOUNT"
  tags          = { Service = "access-analyzer" }
}
