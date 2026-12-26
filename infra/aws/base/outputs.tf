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

# ---------- ③단계 (켜기 전에는 null) ----------
output "cloudfront_domain" {
  description = "앱 주소 (https://<이 값>). /api/* 는 비공개 ALB로 간다"
  value       = one(aws_cloudfront_distribution.main[*].domain_name)
}

output "cloudfront_distribution_id" {
  description = "프론트 배포 후 캐시 무효화(create-invalidation)에 쓰는 ID"
  value       = one(aws_cloudfront_distribution.main[*].id)
}

output "github_frontend_deploy_role_arn" {
  description = "frontend 레포 시크릿 AWS_DEPLOY_ROLE_ARN에 넣는 값. backend용(github_deploy_role_arn)과 다르다"
  value       = one(aws_iam_role.github_frontend_deploy[*].arn)
}

output "ecs_cluster_name" {
  description = "deploy.yml · 켜고 끄기 워크플로의 ECS_CLUSTER 값"
  value       = one(aws_ecs_cluster.main[*].name)
}

output "ecs_services" {
  description = "ECS 서비스 이름 → 태스크 정의 패밀리"
  value       = var.run_stage_enabled ? { for k, t in aws_ecs_task_definition.service : k => t.family } : null
}

output "ecs_capacity" {
  description = "ECS 합계 (모니터링 몫 포함, 사용신청서: 서비스 9 · 컨테이너 11 · 8 vCPU · 16GB)"
  value       = var.run_stage_enabled ? local.ecs_total : null
}

output "nat_instance_id" {
  value = one(aws_instance.nat[*].id)
}
