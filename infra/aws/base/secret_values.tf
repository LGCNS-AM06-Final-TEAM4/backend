# 비밀번호 만들기 · 넣기 (12/18 결정 B안의 금고 7개 + 12/22 JWT · 내부 공유 키 금고에 값을 채운다)
#
# tfstate · 코드에 비밀번호가 남지 않게 두 가지를 쓴다.
#   ephemeral : 실행하는 동안에만 메모리에 있는 값. state에 저장되지 않는다
#   *_wo      : 쓰기 전용 인자. AWS에 보내기만 하고 state에 저장하지 않는다
#               (*_wo_version 이 바뀔 때만 다시 보낸다 → var.secret_generation)
#
# 같은 apply 안에서 같은 ephemeral 값을 Valkey와 금고에 함께 넣어서 둘이 항상 같다.
#
# 값은 ②단계(var.data_stage_enabled = true)에서 RDS · Valkey와 함께 넣는다. 금고에 먼저 넣으면
# 나중에 만드는 Valkey와 비밀번호가 달라지기 때문이다. 그 전까지 금고는 비어 있다.
#
# 넣지 않는 것: OPENAI_API_KEY (사람이 직접 combination 금고에 추가), GOOGLE_CLIENT_ID · GOOGLE_CLIENT_SECRET (사람이 직접
#              identity 금고에 추가), RDS 관리자 비밀번호 (RDS가 직접 관리)
# 서비스별 DB 계정(<스키마>_svc)은 여기서 만든 DB_PASSWORD로 ③단계의 1회성 ECS 작업이 RDS 안에 만든다 (db_init.tf).
# secret_generation을 올리면 그 작업을 다시 돌려야 RDS 계정 비밀번호가 새 값과 맞는다

# 기호를 빼서 JDBC URL · psql · Redis AUTH 어디에 넣어도 따옴표 문제가 없게 한다
ephemeral "aws_secretsmanager_random_password" "redis" {
  count = var.data_stage_enabled ? 1 : 0

  password_length     = 32
  exclude_punctuation = true
}

ephemeral "aws_secretsmanager_random_password" "jwt" {
  count = var.data_stage_enabled ? 1 : 0

  password_length     = 64
  exclude_punctuation = true
}

ephemeral "aws_secretsmanager_random_password" "internal_api" {
  count = var.data_stage_enabled ? 1 : 0

  password_length     = 64
  exclude_punctuation = true
}

ephemeral "aws_secretsmanager_random_password" "db" {
  for_each            = toset(var.data_stage_enabled ? local.business_services : [])
  password_length     = 32
  exclude_punctuation = true
}

# catalog 검색 토큰 서명 키. 영문 · 숫자 64자는 그대로 올바른 Base64이고 풀면 48바이트다 (코드는 32바이트 이상을 요구)
ephemeral "aws_secretsmanager_random_password" "search_token" {
  count = var.data_stage_enabled ? 1 : 0

  password_length     = 64
  exclude_punctuation = true
}

# 공통 금고: REDIS_PASSWORD
resource "aws_secretsmanager_secret_version" "common" {
  count = var.data_stage_enabled ? 1 : 0

  secret_id = aws_secretsmanager_secret.common.id
  secret_string_wo = jsonencode({
    REDIS_PASSWORD = ephemeral.aws_secretsmanager_random_password.redis[0].random_password
  })
  secret_string_wo_version = var.secret_generation
}

# JWT 금고: JWT_SECRET (identity-service · gateway만 연다)
resource "aws_secretsmanager_secret_version" "jwt" {
  count = var.data_stage_enabled ? 1 : 0

  secret_id = aws_secretsmanager_secret.jwt.id
  secret_string_wo = jsonencode({
    JWT_SECRET = ephemeral.aws_secretsmanager_random_password.jwt[0].random_password
  })
  secret_string_wo_version = var.secret_generation
}

# 내부 공유 키 금고: INTERNAL_API_KEY (업무 서비스만 연다)
# secret_generation을 올리면 이 키도 바뀐다. 이 키를 읽는 업무 서비스를 모두 함께 다시 띄운다
resource "aws_secretsmanager_secret_version" "internal_api" {
  count = var.data_stage_enabled ? 1 : 0

  secret_id = aws_secretsmanager_secret.internal_api.id
  secret_string_wo = jsonencode({
    INTERNAL_API_KEY = ephemeral.aws_secretsmanager_random_password.internal_api[0].random_password
  })
  secret_string_wo_version = var.secret_generation
}

# 서비스 금고: 자기 DB_PASSWORD (catalog는 + SEARCH_TOKEN_KEY)
# identity 금고에는 사람이 GOOGLE_CLIENT_ID · GOOGLE_CLIENT_SECRET을 추가한다. 두 키가 없으면 identity 태스크가 시작하지 못한다
# combination 금고에는 사람이 OPENAI_API_KEY를 추가한다 (combination_llm_mode = "live"인데 없으면 태스크가 시작하지 못한다). secret_generation을 올리면 이 JSON으로 덮어써지니
# 그때는 OPENAI_API_KEY와 GOOGLE_* 값을 다시 넣어야 한다
resource "aws_secretsmanager_secret_version" "service" {
  for_each  = var.data_stage_enabled ? aws_secretsmanager_secret.service : {}
  secret_id = each.value.id
  secret_string_wo = jsonencode(merge(
    { DB_PASSWORD = ephemeral.aws_secretsmanager_random_password.db[each.key].random_password },
    each.key == "catalog-service" ? { SEARCH_TOKEN_KEY = ephemeral.aws_secretsmanager_random_password.search_token[0].random_password } : {},
  ))
  secret_string_wo_version = var.secret_generation
}
