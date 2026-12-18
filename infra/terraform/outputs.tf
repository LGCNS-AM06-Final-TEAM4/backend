output "vpc_id" {
  description = "VPC ID"
  value       = aws_vpc.main.id
}

output "public_subnet_ids" {
  description = "Public Subnet ID 목록"
  value       = aws_subnet.public[*].id
}

output "private_subnet_ids" {
  description = "Private Subnet ID 목록"
  value       = aws_subnet.private[*].id
}

output "nat_instance_id" {
  description = "NAT 인스턴스 ID (평일 08:45 기동, 18:00 중지)"
  value       = aws_instance.nat.id
}

output "ecr_repository_urls" {
  description = "서비스별 ECR 리포지토리 URL 맵"
  value       = { for k, v in aws_ecr_repository.services : k => v.repository_url }
}

output "ecs_cluster_name" {
  description = "ECS Fargate 클러스터 이름"
  value       = aws_ecs_cluster.main.name
}

output "ecs_service_names" {
  description = "ECS Fargate 서비스 이름 맵"
  value       = { for k, v in aws_ecs_service.services : k => v.name }
}

output "service_discovery_namespace" {
  description = "내부 MSA Cloud Map Private DNS 네임스페이스"
  value       = aws_service_discovery_private_dns_namespace.internal.name
}

output "internal_alb_dns_name" {
  description = "비공개 ALB DNS 이름 (Gateway 단일 진입)"
  value       = aws_lb.internal.dns_name
}

output "rds_endpoint" {
  description = "RDS PostgreSQL 18 엔드포인트"
  value       = aws_db_instance.postgres.endpoint
}

output "valkey_endpoint" {
  description = "ElastiCache Valkey 8 프라이머리 엔드포인트 (TLS 필수)"
  value       = aws_elasticache_replication_group.valkey.primary_endpoint_address
}

output "frontend_bucket_name" {
  description = "프론트엔드 정적 자산 S3 버킷 이름"
  value       = aws_s3_bucket.frontend_assets.bucket
}

output "cloudfront_vpc_origin_id" {
  description = "CloudFront 비공개 ALB VPC Origin ID"
  value       = aws_cloudfront_vpc_origin.internal_alb.id
}

output "cloudfront_domain_name" {
  description = "CloudFront 배포 도메인 (정적 자산 + /api/* 게이트웨이)"
  value       = aws_cloudfront_distribution.frontend.domain_name
}

output "github_actions_deploy_role_arn" {
  description = "GitHub Actions OIDC 배포용 IAM Role ARN (main 브랜치 전용)"
  value       = aws_iam_role.github_actions_deploy.arn
}
