# 요리조리 AWS 인프라 (Terraform)

AWS 서울 리전(`ap-northeast-2`) 단일 상시 스택 기준 IaC 구성입니다.

## 구성 요약

- **리전**: AWS 서울(`ap-northeast-2`) 단일 리전
- **네트워크 (`network.tf`)**: VPC(`10.40.0.0/16`), Public/Private Subnet 2AZ, IGW, NAT 인스턴스(`combination-service`의 OpenAI / Cloudflare Workers AI 외부 API 호출용), 계층별 Security Group
- **컨테이너 레지스트리 (`ecr.tf`)**: 9개 MSA 서비스 ECR 리포지토리(`IMMUTABLE` 태그, 커밋 SHA 전용 push, `describe-images` 선조회로 재실행 시 idempotent 처리) + 최근 5개 이미지 보존 Lifecycle 정책
- **데이터 (`database.tf`)**:
  - RDS PostgreSQL 18 (Secrets Manager 마스터 비밀번호 자동 관리, 운영 기본 `deletion_protection = true`, `skip_final_snapshot = false`, 백업 보관 7일)
  - ElastiCache Valkey 8 (`transit_encryption_enabled = true` TLS 필수, ECS Java 서비스 `REDIS_SSL_ENABLED=true` / `combination-service` `REDIS_URL=rediss://...` 연결)
  - Secrets Manager 시크릿 3종(`db_credentials`, `app_jwt`, `ai_api_keys`)을 ECS Task Definition `secrets` (`valueFrom`)로 직접 매핑
- **컴퓨팅 / 서비스 디스커버리 (`ecs.tf`)**: ECS Fargate 클러스터, 9개 서비스 `aws_ecs_task_definition` 및 `aws_ecs_service`(초기 `desired_count = 0`), Cloud Map Private DNS(`yorijori.local`), 비공개 ALB -> `gateway` 단일 진입점(모든 `/api/**` 및 `/api/combinations/**`는 Gateway 경유)
- **엣지 / 프론트엔드 (`cloudfront.tf`)**: 프론트엔드 정적 자산 S3 버킷 + CloudFront OAC + `aws_s3_bucket_policy` 읽기 허용 + CloudFront VPC Origin(`/api/*` -> 비공개 ALB Gateway) + SPA 라우팅 새로고침 대응 `custom_error_response`(403/404 -> `/index.html`, 200)
- **비용 절감 스케줄 (`scheduler.tf`)**:
  - 평일 `08:45 KST`: NAT 인스턴스 및 RDS PostgreSQL 선기동 (ECS 기동 전 DB 준비 완료로 Flyway 재시작 루프 방지)
  - 평일 `09:00 KST`: `ecs_scheduled_services`에 등록된 ECS Fargate 서비스 `DesiredCount = 1` 확장 (초기 기본값 `[]`, 첫 `deploy.yml` 성공 후 9개 활성화)
  - 평일 `18:00 KST`: 등록된 ECS 서비스 `DesiredCount = 0` 축소 및 NAT 인스턴스·RDS 중지
  - **비용 참고**: ElastiCache Valkey 8은 AWS 예약 정지/시작을 지원하지 않아 상시 과금됩니다(`cache.t4g.micro` 단일 노드 기준).
- **CI/CD 인증 (`iam_oidc.tf`)**: GitHub Actions OIDC Provider + `LGCNS-AM06-Final-TEAM4/backend` **`main` 브랜치 전용** 배포 IAM Role (고정 액세스 키 미사용, `ecs:UpdateService`/`DescribeServices`는 서비스 ARN 제한, `ecs:RegisterTaskDefinition`/`DescribeTaskDefinition`은 AWS IAM 제약상 `*` 분리)

## Secrets Manager JSON 키 규격

ECS 태스크 정의 `secrets` 블록은 아래 3개 시크릿의 JSON 키를 참조합니다. `terraform apply` 이후 AWS 콘솔 또는 CLI로 실제 값을 1회 등록합니다.

1. **`yorijori/prod/db-service-credentials` (`aws_secretsmanager_secret.db_credentials`)**
   ```json
   {
     "identity_db_password": "<identity_svc 비밀번호>",
     "catalog_db_password": "<catalog_svc 비밀번호>",
     "preference_db_password": "<preference_svc 비밀번호>",
     "combination_db_password": "<combination_svc 비밀번호>",
     "orders_db_password": "<orders_svc 비밀번호>",
     "community_db_password": "<community_svc 비밀번호>"
   }
   ```
2. **`yorijori/prod/jwt-signing` (`aws_secretsmanager_secret.app_jwt`)** (`gateway`, `identity-service` 주입)
   ```json
   {
     "JWT_SECRET": "<충분한 길이의 HS256/512 서명 키>"
   }
   ```
3. **`yorijori/prod/ai-api-keys` (`aws_secretsmanager_secret.ai_api_keys`)** (`combination-service` 주입)
   ```json
   {
     "OPENAI_API_KEY": "<OpenAI API 키>",
     "CLOUDFLARE_ACCOUNT_ID": "<Cloudflare Account ID>",
     "CLOUDFLARE_API_TOKEN": "<Cloudflare Workers AI 토큰>"
   }
   ```

## RDS PostgreSQL 18 스키마 부트스트랩 (`sql/bootstrap_rds_schemas.sql`)

RDS 최초 생성 직후 VPC 내부(배스천/SSM 포트포워딩 등)에서 마스터 계정(`yorijori_admin`)으로 `sql/bootstrap_rds_schemas.sql`을 1회 실행해 6개 스키마(`identity`, `catalog`, `preference`, `combination`, `orders`, `community`)와 `<스키마>_svc` 계정을 생성합니다.

```bash
# 1) 복사본에서 6개의 CHANGE_ME_STRONG_PW_* 값을 Secrets Manager(db-service-credentials) 값과 동일하게 치환
cp sql/bootstrap_rds_schemas.sql /tmp/bootstrap_rds_schemas.local.sql
# (편집기로 비밀번호 치환 후 실행)

# 2) RDS 마스터 계정으로 1회 실행 (SSL 필수)
PGSSLMODE=require psql \
  "host=<rds_endpoint_host> port=5432 dbname=yorijori user=yorijori_admin" \
  -f /tmp/bootstrap_rds_schemas.local.sql

# 3) 비밀번호가 포함된 임시 SQL 파일 즉시 삭제
rm -f /tmp/bootstrap_rds_schemas.local.sql
```

## 사전 검증 명령

```bash
cd infra/terraform
terraform fmt -check -recursive
terraform init -backend=false
terraform validate
```

- `.terraform.lock.hcl`은 `linux_amd64` 및 `darwin_arm64` 프로바이더 해시를 고정하므로 저장소에 커밋해 유지합니다. `.terraform/` 디렉터리는 커밋하지 않습니다.

## 최초 배포 순서 체크리스트

1. 원격 상태 저장용 S3 버킷 생성 후 `versions.tf`의 `backend "s3"` 블록 주석을 해제합니다.
2. `terraform.tfvars.example`을 복사해 로컬 `terraform.tfvars`를 작성합니다(`terraform.tfvars`는 커밋 금지). 첫 적용에서는 `ecs_scheduled_services = []` 상태를 유지해 미배포 `bootstrap` 태그의 09:00 재시작 루프를 방지합니다.
3. `terraform apply` 완료 후 `sql/bootstrap_rds_schemas.sql`을 RDS에 1회 실행하고, 위 Secrets Manager 3종 시크릿 값을 등록합니다.
4. 출력된 `github_actions_deploy_role_arn`을 GitHub Repository Secret `AWS_DEPLOY_ROLE_ARN`에 등록하고 Repository Variable `AWS_DEPLOY_ENABLED=true`로 전환한 뒤, `deploy.yml`을 1회 성공시켜 9개 서비스의 실제 커밋 SHA 이미지를 ECR에 푸시하고 Task Definition을 갱신합니다.
5. 첫 `deploy.yml` 배포가 완료되면 `terraform.tfvars`의 `ecs_scheduled_services`에 9개 서비스를 모두 활성화하고 `terraform apply`를 재실행해 평일 09:00/18:00 스케줄러를 켭니다.
