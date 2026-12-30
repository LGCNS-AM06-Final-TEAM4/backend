# AWS 인프라 (Terraform)

기준 문서: AWS 구성도 v41 (서울, ECS Fargate, 2 AZ, 평일 09:00~18:00).
리소스는 Terraform으로만 만들어요. 콘솔에서 직접 만들거나 고치지 않아요.

## 구조

| 폴더 | 만드는 것 | 상태 저장 |
|---|---|---|
| `bootstrap/` | tfstate용 S3 버킷 하나 | 로컬 파일 (커밋 안 함) |
| `base/` | 나머지 전부 (상시) | bootstrap 버킷 |

`base/`는 단계별로 채워요.

| 단계 | 내용 | 상태 |
|---|---|---|
| ① 기초 | VPC · 서브넷 6개 · IGW · 라우트 · S3 Gateway Endpoint · 보안 그룹 · ECR 9개 · Secrets Manager 9개(빈 금고: 공통 1 + JWT 1 + 내부 공유 키 1 + 서비스별 6) · GitHub OIDC 역할 · 앱 S3 버킷 · Cloud Map(이름공간 1개 · 이름 5개) | ✅ 코드 · plan |
| ② 데이터 | RDS PostgreSQL (db.t4g.small, 관리자 비밀번호는 RDS가 Secrets Manager에 직접 보관 → 10번째 비밀) · ElastiCache Valkey 8 (cache.t4g.micro, TLS + AUTH) · 비밀값 생성 · EventBridge RDS 시작·정지 (휴강일 제외 기간 3개). `data_stage_enabled = true`일 때만 생김 | ✅ 코드 · plan |
| ③ 실행 | NAT 인스턴스(t4g.micro, 평일 시작·정지) · 비공개 ALB · ECS 클러스터 · 서비스 8개(태스크 0개로 시작) · CloudFront(VPC Origin + S3 OAC). `run_stage_enabled = true`일 때만 생기고 ②단계가 켜져 있어야 함. 상품 적재 작업은 정의만 만들고 사람이 돌림. 모니터링과 CloudWatch 알림은 코드만 있고 꺼져 있음(아래 "모니터링과 알림") | ✅ 코드 · plan |

## 준비

| 필요한 것 | 확인 |
|---|---|
| Terraform 1.17 이상 | `terraform version` |
| AWS CLI 프로필 `yorijori` (서울) | `aws sts get-caller-identity --profile yorijori` |

## 처음 한 번: bootstrap

```bash
export AWS_PROFILE=yorijori
cd infra/aws/bootstrap
terraform init
terraform plan
terraform apply
```

마지막에 나오는 `tfstate_bucket` 이름을 다음 단계에서 써요.
`bootstrap/terraform.tfstate`는 커밋하지 마세요 (`.gitignore`). 잃어버려도 버킷은 남아 있어요.

## base

```bash
cd infra/aws/base
terraform init -backend-config="bucket=yorijori-tfstate-$(aws sts get-caller-identity --query Account --output text)"
terraform plan -out=base.tfplan
terraform apply base.tfplan
```

- `plan` 결과를 끝까지 읽고 `apply` 해요. 특히 `to destroy`가 0인지 봐요.
- 상태 파일은 S3에 있고 잠금(`use_lockfile`)이 걸려서 두 사람이 동시에 `apply`할 수 없어요.

### ②단계 켜기

12/28에 켰어요. `variables.tf`의 `data_stage_enabled` 기본값이 `true`라서 그대로 `plan` · `apply` 하면 돼요.
`false`로 되돌리면 RDS · Valkey가 삭제 대상이 되니 바꾸지 않아요. 스위치는 `-var`로 바꾸지 않고 꼭 코드에서 바꿔 커밋해요. `-var`로만 켜면 다음 사람이 그냥 `apply`할 때 삭제 대상으로 나와요.

### 서비스 내부 주소 (Cloud Map)

VPC 안에서만 조회되는 주소예요. 이름은 ①단계에서 만들고, 실제 IP는 ③단계에서 ECS 태스크가 뜰 때 자동으로 등록돼요. 그 전에는 조회해도 답이 없는 게 정상이에요.

| 대상 | 주소 |
|---|---|
| eureka-server | `http://platform.yorijori.internal:8761/eureka/` |
| config-server | `http://platform.yorijori.internal:8888` |
| combination-service | `http://combination.yorijori.internal:8085` |
| preference-service | `http://preference.yorijori.internal:8084` |
| catalog-service | `http://catalog.yorijori.internal:8082` |
| order-service | `http://order.yorijori.internal:8086` |

- eureka와 config는 한 태스크에서 같이 돌아서 이름(`platform`) 하나를 포트만 다르게 써요.
- preference 주소는 catalog의 상품 검색이 써요(`SEARCH_PREFERENCE_URL`). combination도 Eureka와 Config Server에 연동하고, Catalog 현재가와 Order 저장 상태는 Cloud Map 주소로 불러요(`CATALOG_SERVICE_URL`, `ORDER_SERVICE_URL`). Gateway는 Eureka의 `lb://combination-service`로 찾아요.
- AWS Config Server는 Git 모드에서 `combination-service/prod` 설정을 조회해요. 조회에 성공하고 원격 모델 설정 키가 없으면 combination의 기본값을 사용해요. 원격 값을 지정하려면 Config 저장소의 `combination-service-prod.yml`에 추가해요. ECS에서는 `CONFIG_SERVER_FAIL_FAST=true`라 Config Server에 연결하지 못하거나 조회가 실패하면 combination 기동이 중단돼요.
- combination에도 기존 공유 금고의 `INTERNAL_API_KEY`를 주입해요. 실행 역할의 금고 읽기 권한은 태스크의 secrets 참조에서 자동으로 계산해요.
- Terraform 적용과 다음 배포 전에는 새 주소·환경변수가 실행 중인 태스크에 반영되지 않아요. 실제 리소스 적용은 인프라 담당자가 확인해요.
- 나머지 업무 서비스는 Eureka로 찾아서 여기에 넣지 않아요. preference·catalog·order도 Eureka에는 그대로 등록돼요.
- 요금은 사설 호스팅 영역 1개, 월 0.50달러예요. 만들 때와 매달 1일에 한 달 치가 나가요 ([Route 53 요금](https://aws.amazon.com/route53/pricing/)). 이름을 늘려도 요금은 같아요. ECS가 등록하는 태스크와 사설 DNS 조회가 무료예요 ([Cloud Map 요금](https://aws.amazon.com/cloud-map/pricing/)).

### ③단계 켜기

③단계도 12/28에 켰고 `run_stage_enabled` 기본값이 `true`예요. `false`로 되돌리면 ③단계 리소스가 모두 삭제 대상이 되니 바꾸지 않아요. 아래는 처음 켤 때 알아 둘 점이에요.
②단계 없이 켜면 `plan`이 바로 멈춰요 (태스크가 RDS · Valkey 주소와 금고 값을 쓰고, NAT 일정이 ②단계 Scheduler 역할을 같이 써서).

- 켜는 순간부터 요금: 비공개 ALB와 NAT 인스턴스(+ 디스크 8GiB · 공인 IPv4). **태스크가 0개여도 나가요.** ALB는 끄는 기능이 없어서 밤 · 주말에도 나가고, NAT는 만들자마자 켜진 채라 다음 평일 18:10까지 나가요. ECS는 태스크를 늘릴 때부터예요.
- 태스크를 늘리기 전에 `yorijori/dev/identity-service` 금고에 `GOOGLE_CLIENT_ID`와 `GOOGLE_CLIENT_SECRET`을 사람이 넣어야 해요. 이미 있는 `DB_PASSWORD`는 그대로 두고 두 값을 한 번에 저장해요. 없으면 identity 태스크가 시작하지 못해요.
- 태스크를 늘리기 전에 아래 "DB 계정 만들기"를 한 번 돌려요. 안 하면 Java 서비스 5개가 DB에 접속하지 못해 종료돼요.
- 상품 검색은 DB의 `catalog.dictionary_release`에 `SEARCH_DICTIONARY_VERSION`과 같은 버전이 `PUBLISHED`로 있어야 돼요. 아래 "상품 데이터 넣기"가 상품과 함께 넣어요. 그 전에는 검색이 503이에요.
- 값이 정해지지 않은 환경변수(재료 사전 `SEARCH_INGREDIENT_*`)는 `service_extra_env`(`base/variables.tf`)에 이름만 적어 뒀어요. 비어 있는 동안 해당 기능은 닫혀 있어요. 홈 스와이프 값은 아래 "홈 스와이프 켜기"에서 따로 켜요.
- 서비스는 정해진 서비스만 부를 수 있어요. 새 호출을 만들면 아래 "서비스끼리 부르는 길"을 봐요.
- CloudFront VPC Origin은 배포 완료까지 최대 15분 걸려요. ALB 보안 그룹은 VPC Origin이 만든 보안 그룹(`CloudFront-VPCOrigins-Service-SG`)에서만 받는데, 이 그룹은 VPC Origin이 생긴 뒤에 있어요. 처음 `apply`가 이 그룹을 못 찾아 멈추면 `apply`를 한 번 더 해요.
- ECS 서비스는 태스크 0개로 만들어요. 이미지 태그 `bootstrap`은 ECR에 없어서, deploy.yml로 이미지를 올리기 전에 태스크를 늘리면 이미지를 못 받아 실패해요.
- 태스크 수와 실행 중인 태스크 정의는 GitHub Actions가 바꿔서 Terraform은 무시해요. Terraform에서 환경변수를 바꾸면 다음 deploy.yml 실행 때 반영돼요.
- `apply`가 끝나면 GitHub 저장소 변수 `ECS_ROLLOUT_ENABLED`를 `true`로 바꾸고 deploy.yml을 `all`로 한 번 돌려요. 그 전에는 이미지만 올라가요. 켠 뒤에는 ECS 이름이 다르거나 권한이 없으면 배포가 실패로 끝나요.
- 태스크를 늘리는 순서: platform(eureka · config)이 healthy가 된 뒤 업무 서비스 6개, 마지막에 gateway예요. Java 서비스는 Config Server가 없으면 재시도 없이 약 10초 만에 종료돼요 (`SPRING_CLOUD_CONFIG_FAIL_FAST=true`).
- 공통 설정은 `config-server/src/main/resources/config-repo`에 있어요. 이미지에 들어가서, 바꾸면 platform을 배포한 뒤 그 설정을 읽는 서비스도 배포해요. GitHub의 config 저장소는 AWS에서 읽지 않아요.
- 배포하는 동안만 새 태스크를 하나 더 띄우고, 새 태스크가 준비되면 옛 태스크를 꺼요 (`minimum 100 / maximum 200`). 몇 분 동안 태스크 요금이 두 배예요. 새 태스크가 계속 못 뜨면 ECS가 마지막으로 성공한 배포로 되돌려요.
- platform도 같은 방식이에요. 먼저 끄고 띄우면 그동안 뜨는 Java 서비스가 Config Server를 못 찾아 종료되기 때문이에요. 대신 새 Eureka가 빈 목록으로 시작해서, 서비스들이 스스로 다시 등록할 때까지 API가 30초~1분쯤 503일 수 있어요. 발표나 시연 직전에는 `all`이나 platform 배포를 피해요.
- 배포로 바뀐 주소를 gateway가 아는 데 최대 13초쯤 걸려요. 그 사이 사라진 주소로 간 요청은 2초 뒤 503이에요.
- Java 업무 서비스의 상태 확인에는 DB와 Valkey가 들어 있지 않아요. 끊겨도 태스크가 교체되지 않으니, 배포한 뒤에는 로그에서 접속 오류가 없는지 봐요.
- 아침: NAT · RDS가 08:40에 켜지고 08:45부터 태스크를 늘려요. 저녁: 18:00에 태스크를 0개로 줄인 뒤 18:10에 NAT · RDS를 꺼요.

### 게시 사진 올리기

community-service가 presigned PUT 주소를 만들고 브라우저가 S3에 바로 올려요. ③단계에서만 생기고 고정 요금은 없어요 (`base/photo_upload.tf`).

| 경로 | 쓰임 | community-service 권한 | CloudFront |
|---|---|---|---|
| `community/tmp/` | 게시 전 사진. 올린 뒤 1~2일 사이에 지워져요 | 올리기 · 읽기 · 지우기 | 막힘 |
| `community/feeds/` | 게시한 사진 | 올리기 · 지우기 | 공개 |

- 게시 사진을 지워도 CloudFront에 남은 복사본은 하루까지 보일 수 있어요. 올릴 때 `Cache-Control`을 짧게 넣으면 그 시간만큼으로 줄어요. S3에는 이전 버전이 7일 남지만 CloudFront로는 열 수 없어요.
- S3 업로드는 CloudFront 주소의 화면에서만 돼요 (CORS). 로컬 화면을 열지는 아직 정하지 않았어요.
- ③단계를 켠 뒤에 이 내용을 `apply`하면 community 태스크 정의가 새 리비전으로 바뀌어서 plan에 `1 to destroy`가 나와요. 그 하나는 정상이고, 다음 community 배포 때 반영돼요.

### DB 계정 만들기 (③단계 뒤 한 번)

RDS 안에 스키마 6개와 서비스별 계정(`<스키마>_svc`)을 만들고, 피드 검색용 확장 `pg_bigm`을 `community` 스키마에 설치해요. `apply`로는 실행되지 않아서 사람이 직접 돌려요.
다시 돌려도 데이터는 그대로이고 비밀번호만 금고 값에 맞춰요. 비밀번호가 바뀌지 않았다면 서비스를 켜 둔 채 돌려도 돼요. `secret_generation`을 올린 뒤에는 꼭 다시 돌리고 서비스도 다시 띄워요.

RDS와 NAT 인스턴스가 켜져 있을 때 실행해요.

```bash
export AWS_PROFILE=yorijori AWS_REGION=ap-northeast-2
cd infra/aws/base
CLUSTER=$(terraform output -raw ecs_cluster_name)
SUBNET=$(terraform output -json subnet_ids | jq -r '.app[0]')
SG=$(terraform output -json security_group_ids | jq -r '.ecs')
TASK=$(aws ecs run-task --cluster "$CLUSTER" --task-definition yorijori-dev-db-init --launch-type FARGATE \
  --network-configuration "awsvpcConfiguration={subnets=[$SUBNET],securityGroups=[$SG],assignPublicIp=DISABLED}" \
  --query 'tasks[0].taskArn' --output text)
aws ecs wait tasks-stopped --cluster "$CLUSTER" --tasks "$TASK"
aws ecs describe-tasks --cluster "$CLUSTER" --tasks "$TASK" \
  --query 'tasks[0].{exitCode:containers[0].exitCode,reason:stoppedReason}'
aws logs tail /ecs/yorijori-dev/db-init --since 15m
```

- 성공: `exitCode`가 `0`이고 로그에 `완료: 스키마 6개와 서비스 계정이 준비됐어요`와 `완료: pg_bigm이 준비됐어요`가 나와요.
- `실패: pg_bigm을 준비하지 못했어요`가 나와도 계정과 권한은 준비된 상태라 서비스는 쓸 수 있어요. RDS가 `pg_bigm`을 불러오지 않았다고 나오면 RDS를 재시작한 뒤 다시 돌려요. 파라미터 그룹(`yorijori-postgres18`)은 붙이거나 값을 바꾼 뒤 재시작해야 적용돼요. RDS를 새로 만들 때는 처음부터 적용돼 있어요.
- `exitCode`가 `0`이 아니면 로그에서 이유를 보고, 고친 뒤 같은 명령을 다시 돌려요.
- `exitCode`가 `null`이면 작업이 시작하지 못한 거예요. `reason`에서 이미지 받기(NAT)나 금고 읽기 오류를 확인해요.

### 상품 데이터 넣기 (catalog-service가 뜬 뒤 한 번)

S3의 상품 배치를 catalog DB에 넣고 건수를 대조해요. `apply`로는 실행되지 않아서 사람이 직접 돌려요.
상품이 이미 있으면 아무것도 바꾸지 않고 멈춰요. 받은 파일의 해시가 다르거나 중간에 실패해도 DB는 그대로예요.

"DB 계정 만들기"가 끝나고 catalog-service가 정상으로 떠 있을 때 실행해요. 테이블을 catalog-service가 만들기 때문이에요.

어느 배치를 넣을지는 코드에 적지 않고 실행할 때 넘겨요. 세 값 모두 기본값이 없어서, 빠지거나 모양이 틀리면 S3를 읽기 전에 멈춰요.

| 값 | 어디서 보나요 |
|---|---|
| `BATCH_ID` | S3 `catalog/dev/batches/` 아래 폴더 이름 |
| `MANIFEST_SHA256` | 업로드 결과 파일의 `manifestSha256` (그 폴더 `manifest.json`의 SHA-256) |
| `ATTRIBUTE_DICTIONARY_VERSION` | 원본 데이터 `manifest.json`의 `dictionary_version`. 배치 안에는 없는 값이라 틀리게 적어도 작업이 알아채지 못해요. 한 번 더 확인해요 |

```bash
export AWS_PROFILE=yorijori AWS_REGION=ap-northeast-2
cd infra/aws/base
ACTION=load
BATCH_ID=여기에_배치_번호
MANIFEST_SHA256=여기에_해시
ATTRIBUTE_DICTIONARY_VERSION=여기에_속성_사전_버전
# 두 컨테이너에 같은 값을 넘긴다. 서로 다르면 작업이 멈춘다
OVERRIDES=$(jq -nc --arg a "$ACTION" --arg b "$BATCH_ID" --arg m "$MANIFEST_SHA256" --arg v "$ATTRIBUTE_DICTIONARY_VERSION" \
  '[{name: "BATCH_ID", value: $b}, {name: "MANIFEST_SHA256", value: $m}, {name: "ATTRIBUTE_DICTIONARY_VERSION", value: $v}] as $batch
   | {containerOverrides: [{name: "fetch", environment: $batch}, {name: "load", environment: ($batch + [{name: "ACTION", value: $a}])}]}')
CLUSTER=$(terraform output -raw ecs_cluster_name)
SUBNET=$(terraform output -json subnet_ids | jq -r '.app[0]')
SG=$(terraform output -json security_group_ids | jq -r '.ecs')
TASK=$(aws ecs run-task --cluster "$CLUSTER" --task-definition yorijori-dev-catalog-load --launch-type FARGATE \
  --network-configuration "awsvpcConfiguration={subnets=[$SUBNET],securityGroups=[$SG],assignPublicIp=DISABLED}" \
  --overrides "$OVERRIDES" \
  --query 'tasks[0].taskArn' --output text)
aws ecs wait tasks-stopped --cluster "$CLUSTER" --tasks "$TASK"
aws ecs describe-tasks --cluster "$CLUSTER" --tasks "$TASK" \
  --query 'tasks[0].{containers:containers[].{name:name,exitCode:exitCode,reason:reason},reason:stoppedReason}'
aws logs tail /ecs/yorijori-dev/catalog-load --since 15m --format short
```

- 성공: `fetch`와 `load`의 `exitCode`가 모두 `0`이고 로그 마지막 줄이 `완료: 대조표가 모두 일치해요`예요.
- `상품을 넣고 있어요` 뒤로 몇 분 동안 로그가 없을 수 있어요. 적재와 마지막 통계 정리(`ANALYZE`)가 오래 걸리는 것이니 끄지 말고 기다려요.
- 예상 건수는 받은 파일에서 따로 세요. 로그의 `파일에서 VERIFIED인 상품` 수가 데이터의 `validation-report.json`에 있는 `verified_true`와 같은지 눈으로 한 번 비교해요.
- `중단: 건수가 예상과 다른 항목이 있어요`가 나오면 데이터는 들어간 상태예요. 다시 넣지 말고 어떤 줄이 `다름`인지 먼저 봐요.
- `ACTION=check`로 바꾸면 대조표만 다시 찍어요. 넣을 때와 같은 배치 값을 넘겨요.
- `ACTION=undo`는 넣은 상품을 재고, 옵션, 카테고리까지 모두 지워요. **서비스가 상품을 쓰기 시작한 뒤에는 쓰지 않아요.**
- 로그는 7일 뒤 지워져요. 대조표와 JSON은 그 전에 따로 저장해요.
- 데이터가 새 버전으로 바뀌면 새 배치를 S3에 올리고 세 값만 바꿔 실행해요. 그래도 코드를 고쳐야 하는 경우는 `base/catalog_load.tf` 맨 위에 있어요.

### 조합 서비스의 OpenAI 연결

조합 서비스는 사용자가 쓴 글에서 장보기 조건을 뽑을 때 OpenAI를 불러요. `combination_llm_mode`(`base/variables.tf`) 하나로 켜고 꺼요.

| 값 | 태스크에 들어가는 것 | 동작 |
|---|---|---|
| `live` (기본값) | `LLM_MODE=live`, 금고의 `OPENAI_API_KEY`, 비용 기록용 단가 2개 | OpenAI를 불러요 |
| `mock` | 없음 | OpenAI 없이 정해진 규칙으로 뽑아요. 금고에 키가 없어도 떠요 |

켜는 순서를 지켜요.

1. `yorijori/dev/combination-service` 금고에 `OPENAI_API_KEY`를 넣어요. 이미 있는 `DB_PASSWORD`는 그대로 두고 함께 저장해요.
2. PR을 병합하고 `apply`해요. plan에는 combination 태스크 정의 교체(`1 to add, 1 to destroy`)만 나와요. 켜져 있는 태스크는 그대로예요.
3. deploy.yml을 `combination-service`로 돌려요. 이때부터 OpenAI를 불러요.

- **금고에 키가 없는데 `apply`하고 배포하면** 새 태스크가 시작하지 못해요. 켜져 있던 태스크는 계속 돌고 ECS가 이전 배포로 되돌리지만, 최신 태스크 정의에 연결이 남아서 키를 넣거나 `mock`으로 바꿔 `apply`할 때까지 다음 배포도 실패해요.
- **되돌리기**: `combination_llm_mode` 기본값을 `mock`으로 바꿔 `apply`하고 combination을 배포해요. 급하면 `-var="combination_llm_mode=mock"`으로 먼저 `apply`하고 기본값도 바로 바꿔요. 안 바꾸면 다음 `apply` 때 `live`로 돌아가요. 금고의 키는 남겨 둬도 돼요.
- 금고의 키를 바꾸면 combination을 다시 배포해요. 켜져 있는 태스크는 새 값을 읽지 않아요.
- OpenAI가 실패하면 조건 추출이 502나 504로 끝나요. 규칙으로 자동으로 바뀌지는 않아요.

### 조합 생성 켜기 (기본 꺼짐)

조합 생성은 비공개 레시피 파일과 작업을 처리하는 worker가 있어야 돌아요. 두 스위치(`base/variables.tf`)로 따로 켜고, 둘 다 꺼져 있으면 AWS에서 바뀌는 것이 없어요 (`base/generation_worker.tf`).

| 스위치 | 켜면 | 끄면 |
|---|---|---|
| `combination_generation_data` | combination API와 worker가 켜질 때 S3에서 파일을 받아요. 조합 생성을 접수할 수 있어요 | 접수가 503이에요 |
| `combination_worker_enabled` | combination 태스크에 `combination-worker` 컨테이너가 하나 늘어요. vCPU, 메모리, 요금은 그대로예요 | 접수한 작업이 처리되지 않아요 |

worker를 켜면 ECS 컨테이너가 11개에서 12개가 돼요 (모니터링 2개 포함). `ecs.tf`의 한도도 12개예요.

켜는 순서를 지켜요.

1. 이 코드가 `main`에 배포된 뒤에 시작해요. 예전 `deploy.yml`은 worker의 이미지를 찾지 못해 배포가 실패해요.
2. 레시피 파일을 앱 버킷의 `private/combination/` 아래에 올려요. 이름에 상품 배치를 넣으면 구분하기 쉬워요. 파일과 내용은 GitHub, 이슈, Discord에 올리지 않아요.
3. `shasum -a 256 <파일>`로 해시를 구해 `combination_generation_data`에 경로와 함께 적고, `combination_worker_enabled`를 `true`로 바꿔요.
4. PR을 병합하고 `apply`해요. plan에는 combination 태스크 정의 교체와 읽기 권한 추가(`2 to add, 1 to destroy`)만 나와요.
5. deploy.yml을 `combination-service`로 돌려요.
6. `/ecs/yorijori-dev/combination-service` 로그에서 `Generation data is ready`(API와 worker 한 번씩)와 `Generation worker started`를 확인해요. **worker가 꺼져 있어도 배포는 성공으로 끝나니** 로그를 꼭 봐요.

- **파일을 받지 못하면** API는 켜지고 조합 생성 접수만 503이에요. worker는 파일을 받을 때까지 작업을 꺼내지 않아요. `Generation data download failed`에 이유가 나와요. `AccessDenied`는 경로가 틀렸거나 파일이 없을 때도 나와요. 파일을 고쳐 올리면 5분 안에 다시 받아요. 해시나 경로를 바꿨으면 `apply`와 배포를 다시 해요.
- **worker가 꺼지면** ECS가 다시 켜요. 켜지고 60초 안에 꺼지면 다시 켜지 않아서 combination을 다시 배포해야 해요.
- **정상이면** 접수가 202이고 작업이 `SUCCEEDED`로 끝나요. 상품은 레시피 파일의 상품 ID로 찾아서 재료 SQL과 `SEARCH_INGREDIENT_DATA_READY`는 쓰지 않아요.
- **`CATALOG_DATA_NOT_READY`로 실패하면** API와 worker의 파일이 다른 거예요. combination을 다시 배포해요.
- **`GENERATION_DATA_PATH cannot be read`가 나오고 worker가 꺼지면** 파일의 형식이 지금 코드와 맞지 않는 거예요. 파일을 만든 담당자에게 확인해요.
- **간식·음료 추천과 집에 있는 양념 빼기**는 preference의 `PREFERENCE_HOME_APPROVED_DICTIONARY`가 정해져야 돌아요. 비어 있으면 worker 로그에 `Preferences not used`가 나오고 메인 조합만 만들어요.
- 파일의 `catalogVersion`은 DB에 넣은 상품 배치와 같아야 해요. 상품을 새 배치로 바꾸면 파일도 바꿔요.
- **되돌리기**: 두 스위치를 `false`와 `null`로 바꿔 `apply`하고 combination을 배포해요.

### 생성 이미지 저장

combination-service가 만든 이미지를 앱 버킷의 `images/combination/dev/`에 바로 올릴 수 있게 권한과 환경변수를 준비해요. ③단계에서만 생기고 고정 요금은 없어요 (`base/image_upload.tf`). 저장하는 코드는 아직 없어요.

- 권한은 이 경로에 올리기(`s3:PutObject`)뿐이에요. 파일이 있는지는 S3에 묻지 말고 DB에 저장한 key로 확인해요.
- `images/`는 CloudFront 공개 경로라서 올리는 즉시 주소를 아는 누구나 볼 수 있어요. 주소는 `S3_IMAGE_PUBLIC_BASE_URL` + `/` + key예요.
- Cloudflare 키 두 개는 아직 연결하지 않았어요. `yorijori/dev/combination-service` 금고에 값을 넣기 **전에** `ecs.tf`의 `secrets`에 연결하면 combination 태스크가 시작하지 못해요.
- ③단계를 켠 뒤에 이 내용을 `apply`하면 combination 태스크 정의가 새 리비전으로 바뀌어서 plan에 `1 to destroy`가 나와요. 그 하나는 정상이고, 다음 combination 배포 때 반영돼요.

### 프로필 사진 저장

identity-service가 회원 프로필 사진을 앱 버킷의 `images/profile/`에 올리고, 바꾼 뒤에는 예전 사진을 지워요. ③단계에서만 생기고 고정 요금은 없어요 (`base/profile_image.tf`).

- 권한은 이 경로에 올리기(`s3:PutObject`)와 지우기(`s3:DeleteObject`)뿐이에요.
- `images/`는 CloudFront 공개 경로라서 주소를 아는 누구나 볼 수 있어요. 지운 사진도 CloudFront에 남은 복사본이 하루쯤 보일 수 있어요.
- ③단계를 켠 뒤에 이 내용을 `apply`하면 identity 태스크 정의가 새 리비전으로 바뀌어서 plan에 `1 to destroy`가 나와요. 그 하나는 정상이고, 다음 identity 배포 때 반영돼요.

### 홈 스와이프 켜기

preference-service가 catalog의 추천판을 받아 홈 카드를 보여 주게 해요. `preference_home`(`base/variables.tf`) 하나로 켜고, 기본은 꺼짐(`null`)이에요. 켜면 간식·음료 추천이 쓰는 조합 문맥(`combination-context`)도 함께 열려요.

켜질 때 컨테이너가 속성 사전 파일을 S3에서 받아요 (`base/preference_home_start.sh`). 상품을 적재할 때 올린 배치의 `raw/attribute-dictionary.json`을 그대로 써서 새로 올릴 파일은 없어요.

- preference 태스크 역할은 그 파일 하나만 읽을 수 있어요.
- 받지 못해도 서비스는 켜지고 찜과 온보딩은 돌아요. 홈 카드와 조합 문맥만 503이에요.
- 실패하면 5초 뒤, 그다음부터 60초마다 다시 받아요. 앱도 1분마다 다시 확인해서, 늦게 받아도 다시 켤 필요가 없어요.
- 요금은 늘지 않아요. 컨테이너 수와 태스크 크기가 그대로예요.

켜는 순서예요.

1. **DB를 먼저 확인해요.** "못 먹어요"에 재료를 등록한 사용자가 한 명이라도 있으면 첫 추천판이 모두에게 적용되지 않아요 (#388이 병합되면 없어지는 제한이에요). 아래 값이 0이어야 해요. 읽기만 하는 SQL이에요.

   ```sql
   SELECT count(*) FROM preference.user_constraint WHERE status = 'ACTIVE' AND target_type = 'INGREDIENT';
   ```

2. `preference_home` 기본값에 네 값을 적어 커밋하고, `develop`에 병합한 뒤 `apply`해요. `batch_id`는 상품을 적재할 때 쓴 `BATCH_ID`예요. 켜져 있는 태스크는 그대로예요. plan에는 preference 태스크 정의 교체, 새 역할과 읽기 권한, 배포 역할의 권한 변경(`3 to add, 1 to change, 1 to destroy`)만 나와요.

   ```hcl
   default = {
     batch_id           = "<적재한 배치 폴더 이름>"
     dictionary_version = "integrated-numeric-v1.1.0"
     dictionary_sha256  = "a5b810051fdf57c34e97bbe7018ef1b1f764a30c6800f6c5e6926f366132d156"
     safety_metadata    = "ADR-0001-2026-12-18-FINAL"
   }
   ```

3. deploy.yml을 `main`에서 `preference-service`로 돌려요. 이때부터 켜져요. `apply`만으로는 켜져 있는 태스크가 바뀌지 않아요. 앱 코드는 12/30에 배포한 `main`에 이미 있어서 `main`에 새로 병합할 것은 없어요.
4. CloudWatch Logs의 preference 로그에서 아래 두 줄을 확인하고, 화면에서 홈 카드가 나오는지 봐요. 배포 뒤 2~3분 안에 나와요.
   - `속성 사전을 받았어요.`
   - `Catalog recommendation applied: … products`

안 될 때는 로그를 봐요.

| 로그 | 뜻과 할 일 |
|---|---|
| `속성 사전을 받지 못했어요 (S3 HTTP 403 …)` | `batch_id`가 틀렸거나 파일이 없거나 권한이 없어요. 목록 권한이 없어서 파일이 없어도 403이에요 |
| `속성 사전을 받지 못했어요 (SHA-256이 다름)` | `dictionary_sha256`과 파일이 달라요 |
| `Catalog recommendation unavailable: NoSuchFileException` | 아직 파일을 받기 전이에요. 1분 뒤 다시 해요 |
| `Catalog recommendation unavailable: dictionary approval` | 추천판의 사전 버전이나 해시가 설정과 달라요 |
| `Catalog recommendation unavailable: safety version` | 추천판의 알레르기 사전 버전이 `safety_metadata`와 달라요 |
| `Catalog recommendation unavailable: HTTP 503` | catalog가 아직 추천판을 내지 않았어요. catalog 로그를 봐요 |
| `Catalog recommendation unavailable: InvalidDataAccessApiUsageException` | 1번의 재료 등록이 있거나 상품 정보가 이전 추천판과 맞지 않아요 |

- **되돌리기**: `preference_home` 기본값을 `null`로 바꿔 `apply`하고 preference를 배포해요. 찜과 온보딩 데이터는 그대로예요.
- **배치 폴더를 지우지 않아요.** 태스크가 켜질 때마다 받아서, 지우면 다음 날 아침부터 홈 카드가 503이에요.
- 상품을 새 배치로 바꾸면 네 값도 함께 확인해요. 사전이 달라졌으면 바꿔야 홈 카드가 나와요.
- 재료를 "못 먹어요"로 등록한 사용자는 켠 뒤에도 홈 카드와 조합 문맥이 503이에요. 지금은 재료 목록이 비어 있어 등록할 수 없어요. 재료 정보(`SEARCH_INGREDIENT_DATA_READY`)를 켜기 전에 preference 담당과 먼저 확인해요.

### Eureka에 등록된 주소 확인 (처음 켠 날)

서비스가 Eureka에 VPC 주소(`10.0.x.x`)로 등록됐는지 봐요. Fargate의 내부용 주소(`169.254.x.x`)로 등록되면 gateway가 서비스를 부르지 못해요. 헬스체크는 자기 컨테이너만 봐서 `morning-up`은 그래도 성공으로 끝나요.
Eureka는 VPC 안에서만 열려 있어서, "DB 계정 만들기"의 태스크 정의로 작은 작업을 한 번 띄워 물어봐요. 명령만 바꿔 실행하므로 DB는 건드리지 않아요.

태스크가 모두 켜진 뒤 `infra/aws/base` 폴더에서 실행해요.

```bash
export AWS_PROFILE=yorijori AWS_REGION=ap-northeast-2
CHECK=$(cat <<'EOF'
exec 3<>/dev/tcp/platform.yorijori.internal/8761 || exit 1
printf 'GET /eureka/apps HTTP/1.0\r\nHost: eureka\r\nAccept: application/json\r\n\r\n' >&3
grep -oE '"(app|ipAddr|status)":"[^"]*"' <&3 | cut -d'"' -f4 | paste -d' ' - - -
EOF
)
CLUSTER=$(terraform output -raw ecs_cluster_name)
SUBNET=$(terraform output -json subnet_ids | jq -r '.app[0]')
SG=$(terraform output -json security_group_ids | jq -r '.ecs')
TASK=$(aws ecs run-task --cluster "$CLUSTER" --task-definition yorijori-dev-db-init --launch-type FARGATE \
  --network-configuration "awsvpcConfiguration={subnets=[$SUBNET],securityGroups=[$SG],assignPublicIp=DISABLED}" \
  --overrides "$(jq -nc --arg c "$CHECK" '{containerOverrides: [{name: "db-init", command: [$c]}]}')" \
  --query 'tasks[0].taskArn' --output text)
aws ecs wait tasks-stopped --cluster "$CLUSTER" --tasks "$TASK"
aws logs tail /ecs/yorijori-dev/db-init --log-stream-names "db-init/db-init/${TASK##*/}" --since 15m --format short
```

- 서비스마다 태스크 1개를 띄운 환경에서는 Java 서비스 6개와 `COMBINATION-SERVICE`가 표시돼요. `GATEWAY 10.0.10.25 UP`처럼 각 태스크가 VPC 주소(`10.0.`으로 시작)와 `UP` 상태로 나오는지 확인해요.
- 필요한 서비스가 빠져 있으면 1분 뒤 다시 확인해요. Gateway를 `lb://combination-service`로 전환하기 전에 Eureka 등록 코드를 포함한 combination 이미지를 배포하고 `COMBINATION-SERVICE`가 `UP`인지 확인해요.
- `169.254.`로 시작하는 주소가 있으면 멈추고, 실행 중인 태스크 정의에 설정이 있는지 봐요. 그 서비스 이름으로 바꿔 실행해요.

```bash
RUNNING=$(aws ecs describe-services --cluster yorijori-dev --services gateway --query 'services[0].taskDefinition' --output text)
aws ecs describe-task-definition --task-definition "$RUNNING" \
  --query "taskDefinition.containerDefinitions[0].environment[?name=='SPRING_CLOUD_INETUTILS_PREFERREDNETWORKS'].value" --output text
```

`10.0.`이 나와야 해요. 비어 있으면 `apply`한 뒤 deploy.yml을 `all`로 다시 돌려요. 값이 있는데도 `169.254.`면 태스크를 끄고 원인을 찾아요.

### 서비스끼리 부르는 길

서비스는 gateway가 넣어 준 `X-User-Id`를 그대로 믿어요. 그래서 실제로 부르는 서비스만 들어오게 보안 그룹으로 막아요. 목록은 `base/security_groups.tf`의 `service_callers` 한 곳에 있어요.

**새 호출을 만들 때는 받는 서비스 줄에 부르는 서비스 이름만 더해요.** 예를 들어 community가 catalog를 부르게 되면 이렇게 해요.

```hcl
"catalog-service" = ["gateway", "order-service", "preference-service", "combination-service", "community-service"]
```

- `apply`하면 바로 열려요. 태스크를 다시 띄울 필요는 없어요.
- 빠뜨리면 로컬에서는 되는데 AWS에서만 연결 시간 초과가 나요.
- Eureka, Config, RDS, Valkey로 가는 길은 이미 모두 열려 있어서 적지 않아요.

예전의 넓은 규칙(서비스끼리 8080~8888 전부)은 `wide_service_rules_enabled = false`로 닫았어요. 목록에 없는 서비스끼리는 연결되지 않아요. 연결이 안 되면 먼저 목록에 빠진 호출이 있는지 봐요. 급하면 `true`로 되돌려 `apply`하면 예전처럼 열려요.

### 태스크 켜고 끄기

RDS · NAT는 EventBridge가 켜고 꺼요. ECS 태스크는 아침에 EventBridge가 켜고 `morning-up`이 한 번 더 확인해요. 저녁에는 `night-down`이 끄고 EventBridge가 한 번 더 꺼요.

| 무엇 | 예약 (한국시간) | 하는 일 |
|---|---|---|
| EventBridge `yorijori-ecs-start-*` | 월~금 platform 08:45, 업무 서비스 6개 08:50, gateway 08:55 | `operation_periods`에 있는 날만 1개로 늘려요. 준비됐는지 확인하지는 않아요. 제때 뜨면 08:58쯤 모두 준비돼요 |
| `morning-up` | 월~금 08:33, 09:17 (몇 시간 늦을 수 있음) | 예비 예약이에요. `operation_periods`에 있는 날만 RDS · NAT를 확인하고 platform → 업무 서비스 → gateway 순서로 1개씩 켜요 |
| `night-down` | 매일 17:35(18:00까지 기다림), 18:20, 20:20 | 휴일 · 주말에도 gateway → 나머지 순서로 0개로 줄이고 남은 태스크가 없는지 봐요 |
| EventBridge `yorijori-ecs-stop-*` | 매일 18:05 | 예비 예약이에요. `night-down`이 늦거나 빠져도 서비스 8개를 0개로 줄여요. 순서는 지키지 않고, 다 꺼졌는지 확인하지도 않아요 |

- **예약 켜기**: ③단계를 `apply`하고 두 파일이 `develop`과 `main`에 모두 있을 때 저장소 변수 `ECS_SCHEDULE_ENABLED`를 `true`로 만들어요. 이 변수는 GitHub Actions 예약(`morning-up`, `night-down`)만 켜고 꺼요. EventBridge는 변수와 상관없이 운영일 아침에 서비스 8개를 켜고 매일 18:05에 꺼요. 처음 손으로 켜 보는 날도 마찬가지예요.
- **손으로 켜고 끄기**: Actions → `morning-up`이나 `night-down` → Run workflow → 브랜치를 꼭 `main`으로 골라요(처음에는 `develop`이 골라져 있어요). 저장소 변수와 상관없이 바로 돌아요.
- **저녁 확인**: 18:15쯤 Actions에서 `night-down`이 초록색인지 봐요. 없거나 실패했으면 18:05 예비 예약이 껐을 수 있지만 확인은 안 해 주니, `night-down`을 손으로 돌려 남은 태스크가 없는지 봐요. 18:10이 지나 RDS · NAT가 꺼져 있어도 끌 수 있어요.
- **GitHub이 멈췄을 때**: 인프라 담당이 ECS 콘솔의 `yorijori-dev` 클러스터에서 서비스마다 원하는 태스크 수를 0으로 바꿔요. gateway부터 해요. 태스크 수는 Terraform이 무시해서 코드와 어긋나지 않아요.
- **18:05 뒤에도 써야 할 때**: 매일 18:05에 꺼지고 `night-down`도 20:20까지 다시 꺼요. 늦게까지 켜 두려면 인프라 담당과 먼저 정해요.
- **아침에 화면이 안 열릴 때**: `morning-up`을 손으로 돌려요. 꺼진 서비스는 켜고, 켜져 있는데 준비되지 않은 서비스는 이름을 알려 줘요. RDS나 Config Server가 늦으면 서비스가 종료되지만 ECS가 다시 띄우니 몇 분 기다려요. 이벤트에 `unable to consistently start tasks`가 보이면 다시 시도하는 간격이 최대 27분까지 길어진 거예요. NAT가 켜졌는지 보고, ECS 콘솔에서 그 서비스를 "새 배포 강제 적용"으로 업데이트해요.
- **08:40~09:00에는 배포하지 않아요**: RDS나 Config Server가 준비되기 전에 새 배포가 시작되면 세 번 실패한 뒤 배포가 되돌려져요. 태스크 수만 늘리는 아침 예약은 새 배포가 아니라서 이 제한에 걸리지 않고 계속 다시 띄워요.
- **켜기 제한 시각**: `morning-up`은 17:30부터 시작되지 않아요. 그 전에 시작했어도 17:50이 지나면 남은 서비스를 켜지 않고 실패로 끝나요. 그때까지 켜진 서비스는 저녁 끄기가 꺼요.
- **낮에 일부러 끌 때**: EventBridge는 다음 운영일 아침까지 다시 켜지 않아요. 늦게 도착한 `morning-up`은 17:30 전이면 다시 켤 수 있으니, 그날 계속 꺼 두려면 Actions에서 `morning-up`을 잠시 꺼 둬요(Disable workflow).
- **휴일 바꾸기**: `operation_periods`만 고쳐요. `apply`해야 RDS · NAT와 아침 ECS 켜기에, `main`까지 병합돼야 `morning-up`에 반영돼요.

### 보안 헤더

CloudFront가 화면, 이미지, API 응답에 보안 헤더 4개를 붙여요 (`base/cloudfront.tf`). 추가 요금은 없어요. `apply`한 뒤 아래로 확인해요.

```bash
CF=$(terraform output -raw cloudfront_domain)
for path in / /images/none.png /api/v1/products; do
  echo "$path"; curl -s -o /dev/null -D - "https://$CF$path" | grep -iE '^(HTTP|strict-transport|x-content-type|x-frame|referrer-policy)'
done
```

세 주소 모두 헤더 4개가 하나씩 나와야 해요. 없는 이미지의 `403`과 로그인하지 않은 API의 `401`은 정상이에요.

### 보안 서비스

WAF(기록만), GuardDuty, Access Analyzer는 승인받아서 켜 두었어요. 스위치를 바꿀 때는 `base/variables.tf`의 기본값을 바꿔 커밋한 뒤 `plan` · `apply` 해요 (`-var`로만 켜지 않아요).

| 스위치 | 만드는 것 | 요금 |
|---|---|---|
| `waf_enabled` | ALB 앞의 WAF. 처음에는 기록만 해요. ③단계가 켜져 있어야 해요 | 월 9달러 + 요청 100만 건마다 0.60달러 |
| `waf_block_enabled` | 기록만 하던 WAF를 차단으로 바꿔요 | 같음 |
| `guardduty_enabled` | GuardDuty 기본 탐지. 추가 보호 기능은 모두 꺼요 | 처음 30일 무료, 그 뒤에는 쓴 만큼 |
| `access_analyzer_enabled` | 계정 밖에서 접근할 수 있는 리소스 찾기 | 무료 |

- **끄기**: 스위치를 `false`로 되돌려 `apply` 해요. plan에 삭제가 나오는 게 정상이에요. GuardDuty는 탐지 기록도 함께 지워져요.
- **1/27까지 꼭 꺼요**: WAF는 태스크가 0개인 밤과 주말에도 요금이 나가고, GuardDuty는 무료 기간이 끝나면 요금이 시작돼요.
- **부하 테스트**: `waf_block_enabled`가 `false`면 막지 않으니 그대로 해도 돼요. 이미 차단으로 바꿨다면 `false`로 되돌려 `apply`한 뒤 시작해요.
- **걸린 요청 보기**: WAF 콘솔(서울) → `yorijori-alb` → 표본 요청. 최근 3시간만 보이고 토큰 · 쿠키 · 검색어 · 본문은 가려져요.

### 모니터링과 알림 (기본 꺼짐)

③단계가 켜져 있을 때만 켤 수 있고, 둘은 따로 켜요. 켤 때는 ②·③단계처럼 `variables.tf`의 기본값을 바꿔 커밋해요.

| 스위치 | 만드는 것 | 요금 (서울, 부가세 제외) |
|---|---|---|
| `monitoring_enabled` | Prometheus + Grafana 태스크(1 vCPU / 2GB, 0개로 시작) · 보안 그룹 · 로그 그룹 · 17:55 끄기 예약 | 태스크를 켠 동안 시간당 약 0.057달러 |
| `alarms_enabled` | CloudWatch 알림 8개 · SNS 주제 · 이메일 구독 | 월 최대 약 0.7달러 (지표 10개까지 무료) |

- **화면 보기**: ECS Exec로 내 컴퓨터의 포트를 Grafana에 연결해요. 밖에서 들어오는 길은 열지 않았고, AWS 권한이 있는 사람만 볼 수 있어요. 컴퓨터에 `session-manager-plugin`이 있어야 해요. 아래를 한 줄씩 실행하고 `http://localhost:3001/d/yorijori-services`를 열어요. 창을 닫거나 20분 동안 쓰지 않으면 끊겨요.

  ```bash
  TASK=$(aws ecs list-tasks --cluster yorijori-dev --service-name monitoring --query 'taskArns[0]' --output text)
  RID=$(aws ecs describe-tasks --cluster yorijori-dev --tasks "$TASK" --query "tasks[0].containers[?name=='grafana'].runtimeId | [0]" --output text)
  aws ssm start-session --target "ecs:yorijori-dev_${TASK##*/}_${RID}" --document-name AWS-StartPortForwardingSession --parameters '{"portNumber":["3000"],"localPortNumber":["3001"]}'
  ```
- **화면을 볼 수 있는 권한은 컨테이너 안에 root로 들어갈 수도 있어요.** 필요한 사람에게만 줘요. ECS Exec는 `monitoring` 서비스에만 켜져 있고, 이 태스크에는 비밀값이 없어요.
- `monitoring_enabled`를 켜면 Java 서비스의 태스크 정의 7개가 새로 등록돼서 plan에 `7 to destroy`가 나와요. 옛 태스크 정의를 새것으로 바꾸는 것이라 정상이에요. 다른 것이 지워지면 멈춰요. `apply` 뒤에 deploy.yml을 `all`로 돌려야 지표 주소가 열려요.
- 모니터링 태스크는 `morning-up`이 켜지 않아요. 필요한 날 인프라 담당이 ECS 콘솔에서 `monitoring` 서비스를 1로 바꾸고, 17:55에 EventBridge가 꺼요. 켜 둔 채로 `night-down`을 손으로 돌리면 남은 태스크가 있다고 실패하니 먼저 0으로 바꿔요.
- 알림 이메일은 저장소에 적지 않아요. `base/alarm.auto.tfvars`(git이 무시함)에 `alarm_email = "주소"`를 적어요. 이 파일이 없는 컴퓨터에서 `apply`하면 구독이 지워지니, `apply`하는 사람 모두가 가지고 있어야 해요. 처음 온 확인 메일의 링크를 눌러야 알림을 받아요.
- `alarms_enabled`와 `guardduty_enabled` 또는 `access_analyzer_enabled`를 함께 켜면 보안 알림도 같은 이메일로 와요 (`base/security_alerts.tf`). GuardDuty는 심각도 4 이상만, Access Analyzer는 새로 찾은 것만 알려요. 알림을 켜기 전에 이미 찾은 것은 메일로 오지 않으니 콘솔에서 한 번 확인해요. GitHub 배포 역할처럼 일부러 연 것은 콘솔에서 보관해요.
- 밤 알림은 18:20부터 ECS 서비스에 태스크가 남았는지, 18:40부터 RDS와 NAT가 켜져 있는지 봐요. `run-task`로 띄운 1회성 작업은 이 알림에 안 잡혀요.

## 규칙

- 리전은 서울만 (`variables.tf`에서 다른 값을 막아요).
- 모든 리소스에 `Project=yorijori`, `Env`, `Service` 태그 (`default_tags`).
- 비밀값은 Terraform 변수 · 코드 · tfstate에 넣지 않아요. 비밀번호는 실행 중에만 만들어(ephemeral) RDS · Valkey · 금고에 쓰기 전용(`*_wo`)으로 보내요. 다시 만들려면 `secret_generation`을 1 올려요.
- `OPENAI_API_KEY`(combination 금고)와 `GOOGLE_CLIENT_ID` · `GOOGLE_CLIENT_SECRET`(identity 금고)은 Terraform이 넣지 않아요. 사람이 직접 추가해요.
- 금고는 서비스가 봐도 되는 값끼리 묶어요: `common`(REDIS_PASSWORD, gateway도 엶) / `jwt`(JWT_SECRET, identity-service와 gateway만 엶) / `internal-api`(INTERNAL_API_KEY, 실제로 읽는 Java 업무 서비스 5개만 엶. gateway와 combination은 안 엶) / 서비스별(자기 DB_PASSWORD, catalog는 + SEARCH_TOKEN_KEY, identity는 + GOOGLE_*. 그 서비스만 엶).
- GitHub Actions는 액세스 키 없이 OIDC 역할로만 접근해요. backend 배포는 `yorijori-github-deploy`를 써요. backend 레포 `main` 브랜치에서만 쓸 수 있고, ECR에 이미지 올리기와 (③단계부터) 우리 클러스터의 ECS 서비스 배포 · 태스크 수 바꾸기, 태스크 · RDS · NAT 상태 조회만 할 수 있어요.
- 프론트 배포는 따로 만든 `yorijori-github-frontend-deploy`를 써요. frontend 레포 `main` 브랜치에서만 쓸 수 있고, 앱 버킷의 `web/` 아래 목록 보기 · 올리기 · 지우기와 우리 CloudFront 캐시 비우기만 할 수 있어요. ③단계를 켤 때 생겨요.
- ECS 실행 역할은 서비스마다 따로 있어요. JWT 금고는 identity-service · gateway만, 내부 공유 키 금고는 Java 업무 서비스 5개만, 서비스 금고는 그 서비스만 열 수 있어요.
- RDS(③단계부터 NAT 인스턴스도) 켜기 · 끄기 기간은 `operation_periods`(`base/variables.tf`)에 있어요. 끝난 기간은 목록에서 빼요. 끝난 일정은 더 돌지 않지만, 남겨 두면 다시 만들거나 고칠 때 AWS가 지난 종료일을 거부할 수 있어요. 빼면 그 기간의 일정 2개(③단계부터 NAT까지 4개)가 plan에 삭제로 나와요.
- 이미 시작한 기간은 시작일 없이 만들어요. 시작일이 지나면 plan에 그 일정의 `start_date`를 지우는 변경이 한 번 나오는데, 정상이에요.
- 비용이 드는 리소스를 추가하거나 사양을 올리는 변경은 인프라 담당 승인 후에 해요.
- 프로젝트가 끝나면(1/27 이후) RDS를 그대로 두지 말고 정리해요. 꺼 둔 RDS는 7일 뒤 AWS가 자동으로 다시 켜요.
- 처음 apply가 중간에 실패해서 다시 실행했다면 `secret_generation`을 1 올려 한 번 더 apply해요. 실패 전에 만들어진 금고와 다시 만든 Valkey의 비밀번호가 달라질 수 있어서예요.
- `secret_generation`을 올리면 서비스 금고가 덮어써져서, 사람이 넣은 `OPENAI_API_KEY`와 `GOOGLE_*` 값을 다시 넣어야 해요.
- `secret_generation`을 올리면 `INTERNAL_API_KEY`도 바뀌어요. 한쪽만 새 키를 쓰면 내부 API 호출이 401로 막히고 기존 회원의 로그인도 실패할 수 있어요. 이 키를 읽는 업무 서비스를 모두 함께 다시 띄워요.
- 프로젝트를 정리할 때는 `-var="rds_deletion_protection=false"`로 apply한 뒤 삭제해요. 마지막 스냅샷은 남아요.
