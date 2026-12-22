# Secrets Manager (12/18 결정: 공통 1 + 서비스별 6, 12/22에 JWT 1 추가, ②단계에 RDS가 관리하는 1개 추가 = 9개)
#
# ECS는 비밀(금고) 단위로 권한을 준다. 금고를 열 수 있으면 안의 값을 전부 본다.
# 그래서 "그 서비스가 보면 안 되는 값"은 다른 금고에 둔다.
#
#   yorijori/dev/common              REDIS_PASSWORD                      ← gateway + 업무 서비스 6개
#   yorijori/dev/jwt                 JWT_SECRET                          ← identity-service + gateway만
#   yorijori/dev/<업무 서비스> × 6    DB_PASSWORD (자기 스키마 계정만)     ← 그 서비스만
#                                    combination은 + OPENAI_API_KEY (+ 이미지 생성 API 토큰)
#   (②단계) RDS 관리자 비밀번호       RDS가 직접 만들고 보관              ← 서비스는 열지 않음
#
# ECS 태스크 정의에서 키 하나만 꺼내 같은 환경변수 이름으로 넣는다 (③단계):
#   valueFrom = "<비밀 ARN>:DB_PASSWORD::"
#
# 여기서는 "빈 금고"만 만든다. 값(버전)은 넣지 않는다 → 비밀값이 코드 · tfstate에 남지 않는다.
# TODO(②단계): DB 비밀번호 · REDIS_PASSWORD · JWT_SECRET 값을 넣는 방법 정하기. OpenAI 키는 사람이 직접 넣어야 함

locals {
  business_services = [
    for name in keys(var.services) : name
    if !contains(["config-server", "eureka-server", "gateway"], name)
  ]
}

# 모두가 같은 값을 쓰는 것. DB 비밀번호가 없어서 gateway에게 열어 줘도 된다
resource "aws_secretsmanager_secret" "common" {
  name                    = "${var.name}/${var.env}/common"
  description             = "Shared env secrets: REDIS_PASSWORD. Values are set outside Terraform."
  recovery_window_in_days = 7 # 지운 뒤 같은 이름으로 다시 만들 수 있을 때까지 기다리는 날 (최소 7일)

  tags = { Service = "common" }
}

# JWT 서명 키. 토큰을 만드는 identity-service와 검증하는 gateway만 쓴다.
# 다른 업무 서비스가 이 키를 보면 토큰을 위조할 수 있어서 common에서 따로 뺐다.
# TODO(③단계): ECS 실행 역할을 만들 때 이 금고는 identity-service · gateway 태스크에만 열어 준다
resource "aws_secretsmanager_secret" "jwt" {
  name                    = "${var.name}/${var.env}/jwt"
  description             = "JWT signing key: JWT_SECRET. Only identity-service and gateway read it. Values are set outside Terraform."
  recovery_window_in_days = 7

  tags = { Service = "jwt" }
}

# 서비스마다 자기 DB 계정 비밀번호. 다른 서비스는 열 수 없다 (스키마별 계정 분리를 지키려고)
resource "aws_secretsmanager_secret" "service" {
  for_each = toset(local.business_services)

  name                    = "${var.name}/${var.env}/${each.key}"
  description             = "${each.key} own secrets: DB_PASSWORD (+ OPENAI_API_KEY for combination). Values are set outside Terraform."
  recovery_window_in_days = 7

  tags = { Service = each.key }
}
