output "vpc_id" {
  value = aws_vpc.main.id
}

output "subnet_ids" {
  value = {
    public = aws_subnet.public[*].id
    app    = aws_subnet.app[*].id
    data   = aws_subnet.data[*].id
  }
}

output "security_group_ids" {
  value = {
    alb   = aws_security_group.alb.id
    ecs   = aws_security_group.ecs.id
    rds   = aws_security_group.rds.id
    cache = aws_security_group.cache.id
    nat   = aws_security_group.nat.id
  }
}

output "ecr_repository_urls" {
  value = { for k, r in aws_ecr_repository.service : k => r.repository_url }
}

output "secret_arns" {
  value = merge(
    { common = aws_secretsmanager_secret.common.arn },
    { jwt = aws_secretsmanager_secret.jwt.arn },
    { internal-api = aws_secretsmanager_secret.internal_api.arn },
    { for k, s in aws_secretsmanager_secret.service : k => s.arn },
  )
}

output "github_deploy_role_arn" {
  description = "GitHub Actions의 aws-actions/configure-aws-credentials role-to-assume 에 넣는 값"
  value       = aws_iam_role.github_deploy.arn
}

output "app_bucket" {
  description = "앱 화면 · 이미지 · 사진 · 적재 CSV 버킷"
  value       = aws_s3_bucket.app.bucket
}

# ---------- ②단계 (켜기 전에는 null) ----------
output "rds_endpoint" {
  description = "서비스 환경변수 DB_HOST 값 (포트 5432, DB 이름 yorijori)"
  value       = one(aws_db_instance.main[*].address)
}

output "rds_master_secret_arn" {
  description = "RDS가 직접 관리하는 관리자 비밀번호 금고 (10번째 비밀). 서비스는 열지 않는다"
  value       = var.data_stage_enabled ? aws_db_instance.main[0].master_user_secret[0].secret_arn : null
}

output "valkey_endpoint" {
  description = "서비스 환경변수 REDIS_HOST 값 (포트 6379, TLS 필수)"
  value       = one(aws_elasticache_replication_group.main[*].primary_endpoint_address)
}
