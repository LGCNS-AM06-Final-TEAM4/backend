# 요리조리 AWS 인프라 (Terraform)

AWS 서울 리전(`ap-northeast-2`) 단일 상시 스택 기준 IaC 구성입니다.

## 구성 요약

- **리전**: AWS 서울(`ap-northeast-2`) 단일 리전
- **네트워크 (`network.tf`)**: VPC(`10.40.0.0/16`), Public/Private Subnet 2AZ, IGW, NAT 인스턴스(`combination-service`의 OpenAI / Cloudflare Workers AI 외부 API 호출용), 계층별 Security Group
- **컨테이너 레지스트리 (`ecr.tf`)**: 9개 MSA 서비스 ECR 리포지토리(`IMMUTABLE` 태그, 커밋 SHA 전용 push, `describe-images` 선조회로 재실행 시 idempotent 처리) + 최근 5개 이미지 보존 Lifecycle 정책
- **데이터 (`database.tf`)**:
  - RDS PostgreSQL 18 (Secrets Manager 마스터 비밀번호 자동 관리, 운영 기본 `deletion_protection = true`, `skip_final_snapshot = false`, 백업 보관 7일)
  - ElastiCache Valkey 8 (`transit_encryption_enabled = true` TLS + `random_password` 32자 `auth_token` 필수, Java 5개 서비스 `REDIS_SSL_ENABLED=true` / `combination-service` `REDIS_HOST`+`REDIS_PORT`+`REDIS_SSL=true`와 공통 `REDIS_PASSWORD` 시크릿 주입)
  - Secrets Manager 시크릿 4종(수동 등록 3종: `db_credentials`, `app_jwt`, `ai_api_keys` + Terraform 자동 생성 1종: `valkey_auth`)을 ECS Task Definition `secrets` (`valueFrom`)로 직접 매핑
- **컴퓨팅 / 서비스 디스커버리 (`ecs.tf`)**: ECS Fargate 클러스터, 9개 서비스 `aws_ecs_task_definition` 및 `aws_ecs_service`(초기 `desired_count = 0`), Cloud Map Private DNS(`yorijori.local`), 비공개 ALB -> `gateway` 단일 진입점(모든 `/api/**` 및 `/api/combinations/**`는 Gateway 경유). 6개 DB 서비스는 `DB_USERNAME`/`DB_PASSWORD` 단일 환경변수 규격으로 통일하며, `combination-service`는 `llm_mode`(기본 `live`)·`openai_model`(기본 `gpt-5.4-mini`) 변수를 통해 제어합니다.
- **엣지 / 프론트엔드 (`cloudfront.tf`)**: 프론트엔드 정적 자산 S3 버킷 + CloudFront OAC + `aws_s3_bucket_policy` 읽기 허용 + CloudFront VPC Origin(`/api/*` -> 비공개 ALB Gateway) + SPA 라우팅 새로고침 대응 `custom_error_response`(403/404 -> `/index.html`, 200)
- **비용 절감 스케줄 (`scheduler.tf`)**:
  - 평일 `08:45 KST`: NAT 인스턴스 및 RDS PostgreSQL 선기동 (ECS 기동 전 DB 준비 완료로 Flyway 재시작 루프 방지)
  - 평일 `09:00 KST`: `ecs_scheduled_services`에 등록된 ECS Fargate 서비스 `DesiredCount = 1` 확장 (초기 기본값 `[]`, 첫 `deploy.yml` 성공 후 9개 활성화)
  - 평일 `18:00 KST`: 등록된 ECS 서비스 `DesiredCount = 0` 축소 및 NAT 인스턴스·RDS 중지
  - **비용 참고**: ElastiCache Valkey 8은 AWS 예약 정지/시작을 지원하지 않아 상시 과금됩니다(`cache.t4g.micro` 단일 노드 기준).
- **CI/CD 인증 (`iam_oidc.tf`)**: GitHub Actions OIDC Provider + `LGCNS-AM06-Final-TEAM4/backend` **`main` 브랜치 전용** 배포 IAM Role (고정 액세스 키 미사용, `ecs:UpdateService`/`DescribeServices`는 서비스 ARN 제한, `ecs:RegisterTaskDefinition`/`DescribeTaskDefinition`은 AWS IAM 제약상 `*` 분리)

## Secrets Manager JSON 키 규격

ECS 태스크 정의 `secrets` 블록은 아래 4개 시크릿의 JSON 키를 참조합니다. 1~3번은 `terraform apply` 이후 AWS 콘솔 또는 CLI로 실제 값을 1회 등록하고, 4번(`valkey-auth`)은 Terraform이 자동 생성·저장합니다.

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
4. **`yorijori/prod/valkey-auth` (`aws_secretsmanager_secret.valkey_auth`)** (Terraform 자동 생성, Valkey 사용 6개 서비스에 `REDIS_PASSWORD` 주입)
   ```json
   {
     "REDIS_PASSWORD": "<Terraform random_password 자동 생성값>"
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

1. **`terraform apply` 실행 전** 암호화된 원격 상태 저장용 S3 버킷을 준비하고 `versions.tf`의 `backend "s3"`(`encrypt = true`) 블록 주석을 해제해 원격 state로 전환합니다(`valkey_auth` 비밀번호 등 민감 정보가 로컬 `terraform.tfstate`에 평문으로 남아 유출되는 것을 방지).
2. `terraform.tfvars.example`을 복사해 로컬 `terraform.tfvars`를 작성합니다(`terraform.tfvars`는 커밋 금지). 첫 적용에서는 `ecs_scheduled_services = []` 상태를 유지해 미배포 `bootstrap` 태그의 09:00 재시작 루프를 방지합니다.
3. `terraform apply` 완료 후 `sql/bootstrap_rds_schemas.sql`을 RDS에 1회 실행하고, ECS 서비스 기동 전에 위 Secrets Manager 수동 등록 대상 3종 시크릿 값을 먼저 등록합니다(`valkey-auth`는 Terraform이 자동 생성). 특히 `combination-service`는 기본 `llm_mode = "live"`로 기동되므로 `yorijori/prod/ai-api-keys`(`ai_api_keys`)에 실제 `OPENAI_API_KEY` 등 JSON 키를 먼저 등록해야 태스크가 정상 시작됩니다.
4. 출력된 `github_actions_deploy_role_arn`을 GitHub Repository Secret `AWS_DEPLOY_ROLE_ARN`에 등록하고 Repository Variable `AWS_DEPLOY_ENABLED=true`로 전환한 뒤, `deploy.yml`을 1회 성공시켜 9개 서비스의 실제 커밋 SHA 이미지를 ECR에 푸시하고 Task Definition을 갱신합니다.
5. 첫 `deploy.yml` 배포가 완료되면 `terraform.tfvars`의 `ecs_scheduled_services`에 9개 서비스를 모두 활성화하고 `terraform apply`를 재실행해 평일 09:00/18:00 스케줄러를 켭니다.

## 운영 주의사항

- **원격 State 필수**: `valkey_auth` 시크릿 값이 Terraform 상태에 기록되므로 `terraform apply` 전 반드시 암호화된 S3 원격 state backend로 전환하고 로컬 state 파일을 보관하지 마세요.
- **태스크 정의 변경 반영 (`ignore_changes = [task_definition]`)**: `aws_ecs_service`는 CI/CD(`deploy.yml`) 배포 리비전 덮어쓰기를 막기 위해 `task_definition` 변경을 무시합니다. 최초 배포 이후 Terraform으로 태스크 정의(`DB_USERNAME`, `REDIS_PASSWORD` 등)를 수정했다면 `deploy.yml` 재실행 또는 `aws ecs update-service --task-definition <새 리비전> --force-new-deployment`로 실행 중 서비스에 새 리비전을 반영해야 합니다.
- **`llm_mode = "live"` 시크릿 선등록**: 운영 ECS의 `combination-service`는 `llm_mode = "live"`가 기본값입니다. 기동 전에 Secrets Manager `ai-api-keys`에 실제 `OPENAI_API_KEY` 등 JSON 키가 등록되어 있지 않으면(`replace-with-*` 포함) 앱 시작 시 검증에 실패합니다.
