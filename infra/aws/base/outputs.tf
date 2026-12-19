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
    { for k, s in aws_secretsmanager_secret.service : k => s.arn },
  )
}

output "github_deploy_role_arn" {
  description = "GitHub Actions의 aws-actions/configure-aws-credentials role-to-assume 에 넣는 값"
  value       = aws_iam_role.github_deploy.arn
}

# ---------- ②단계 ----------
output "rds_endpoint" {
  description = "서비스 환경변수 DB_HOST 값 (포트 5432, DB 이름 yorijori)"
  value       = aws_db_instance.main.address
}

output "rds_master_secret_arn" {
  description = "RDS가 직접 관리하는 관리자 비밀번호 금고 (8번째 비밀). 서비스는 열지 않는다"
  value       = aws_db_instance.main.master_user_secret[0].secret_arn
}

output "valkey_endpoint" {
  description = "서비스 환경변수 REDIS_HOST 값 (포트 6379, TLS 필수)"
  value       = aws_elasticache_replication_group.main.primary_endpoint_address
}
