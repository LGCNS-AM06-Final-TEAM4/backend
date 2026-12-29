# 요리조리 Backend

LG CNS AM Inspire Camp 6기 최종 프로젝트 4조(리테일 도메인) **요리조리** 백엔드·AI·인프라 통합 저장소입니다.

> **한 줄 소개**: 먹을 상황(TPO)은 있지만 무엇을 얼마에 살지 정하기 어려운 사용자를 위해, 상황 기반 메인 요리와 장기 스와이프 취향이 반영된 간식/음료 조합을 이산 금액 슬라이더로 조절해 장바구니에 담는 개인화 커머스 백엔드입니다.

## 기술 스택

### 1. Backend MSA (Java)

| 영역 | 확정 스택 | 비고 |
| --- | --- | --- |
| 언어 | Java 17 (Temurin) | Java 8개 서비스 + `common` 라이브러리 |
| 프레임워크 | Spring Boot 4.1.3 / Spring Cloud 2025.1.5 | Gateway, Eureka, Config, OpenFeign, Resilience4j |
| 빌드 | Gradle 9.8.2 (Wrapper) | Java 전체 서비스를 단일 Gradle 멀티 프로젝트로 빌드 |
| 데이터베이스 | PostgreSQL 18 | 단일 인스턴스 내 서비스별 스키마 6개 및 전용 계정(`<스키마>_svc`) |
| 마이그레이션 | Flyway + JPA `ddl-auto: validate` | `src/main/resources/db/migration/V1__init.sql`부터 버전 관리 |
| 캐시 / 메시징 | Valkey 8.1 (Redis 호환) | 캐시 및 Redis Streams (Kafka 미사용) |
| 동기 통신 | OpenFeign + Eureka (`lb://서비스명`) + Resilience4j | 새 동기 호출 추가 전 인프라 담당자와 협의 |

### 2. AI 조합 서비스 (`combination-service`)

| 항목 | 확정 스택 | 용도 |
| --- | --- | --- |
| 언어 / 프레임워크 | Python 3.11 / FastAPI | 조합 추천 MSA 서비스 (`8085`) |
| ASGI 서버 | Uvicorn `0.x` | 비동기 HTTP 서버 |
| LLM | OpenAI (`gpt-5.4-mini` 기본, 작업별 모델 오버라이드 지원) | 자연어 해석, 상황 분석, 추천 컨셉 생성 (`LLM_MODE=mock/live`) |
| 컨텍스트 추출 | LangExtract + Hybrid Extraction (Rule-based + LLM) | 자연어 정보 구조화 및 원문 추출 근거 확보 |
| 음성 인식 (STT) | OpenAI `gpt-4o-mini-transcribe` + 후처리 GPT-5.4 mini (`STT_BACKEND=openai` 기본), local Whisper `medium` (`STT_BACKEND=local` 기준선) | 이중화 STT 및 2단계 도메인 후보정 (기본 `STT_ENABLED=false`·`LLM_MODE=mock`, 상세: [combination-service/docs/stt.md](combination-service/docs/stt.md)) |
| 이미지 생성 | FLUX.1 [schnell] via Cloudflare Workers AI | 자체 GPU 없이 외부 API로 추천 컨셉 이미지 생성 |
| ORM / DB / 캐시 | SQLAlchemy 2.0 (PostgreSQL 18 `combination` 스키마), Valkey 8.1 | DB 매핑, 트랜잭션, 캐시/스트림 |
| 랭킹 / 데이터 | Score-based Ranking, HTTPX | 상품 후보 적합도 계산 및 비동기 외부 호출 |
| 테스트 / 모니터링 | pytest, pytest-asyncio, Prometheus(`/metrics`), Grafana | 비동기 테스트 및 메트릭 수집 |

### 3. 인프라 · 배포 (`infra/aws/`, `infra/local/`, `docker/`, `.github/workflows/`)

| 항목 | 확정 스택 | 비고 |
| --- | --- | --- |
| 리전 | AWS 서울 (`ap-northeast-2`) 단일 리전 | 타 리전 미사용 |
| 배포 구성 | ECS Fargate (8개 서비스, Config와 Eureka는 한 서비스), 비공개 ALB(Gateway 단일 진입), CloudFront(S3 OAC + VPC Origin `/api/*`), ECR(`IMMUTABLE` SHA), Secrets Manager | GPU 및 별도 AI 서버 미사용 |
| IaC / CI/CD | Terraform (`bootstrap` state 버킷 + `base` 상시 스택) + GitHub Actions OIDC (`main` 브랜치 전용) | 고정 AWS 액세스 키 금지 |
| 운영 시간 | 평일 `09:00~18:00` KST (RDS·NAT `08:40` 켜기 · `18:10` 끄기, ECS 태스크는 `08:45`부터 켜고 `18:00`에 끄기) | 외 시간 ECS 태스크 0개 및 NAT·RDS 중지 (Valkey 8.1은 상시 과금) |
| 외부 AI 호출 | OpenAI API, Cloudflare Workers AI | `combination-service`가 NAT 경유 HTTPS 호출 |
| 캐시 보안 | ElastiCache Valkey 8.1 TLS + AUTH (`transit_encryption_enabled = true`) | 로컬 `127.0.0.1` + `--requirepass`, 운영 ECS는 `REDIS_SSL_ENABLED=true`/`REDIS_SSL=true` + `REDIS_PASSWORD` 시크릿 |
| 로컬 개발 | `docker compose` (`infra/local/`, `config -> eureka -> gateway -> 서비스`) | PostgreSQL 18, Valkey 8.1, `--profile all` 또는 서비스별 프로필 |

## 모듈 구성

```text
yorijori-backend/
├── common/                 공통 응답(ApiResponse), 에러 모델(BusinessException), BaseTimeEntity
├── common-event/           Redis Streams 발행 · 구독, inbox · outbox 공통 모듈 (이벤트를 쓰는 서비스만 의존)
├── config-server/          Spring Cloud Config Server (8888)
├── eureka-server/          Netflix Eureka Discovery Server (8761)
├── gateway/                Spring Cloud Gateway WebFlux (8080)
├── identity-service/       회원 / 인증 (8081)
├── catalog-service/        카테고리 / 상품 (8082)
├── preference-service/     취향 / 스와이프 카드 (8084)
├── combination-service/    AI 조합 추천 FastAPI 서비스 (8085, Python 3.11)
├── order-service/          장바구니 / 주문 (8086)
├── community-service/      커뮤니티 (8087)
├── infra/aws/              AWS 서울(ap-northeast-2) Terraform IaC (bootstrap · base)
├── infra/local/            로컬 docker compose, 버전(versions.env), DB 초기화 스크립트
├── docker/
│   ├── java/Dockerfile     Java 8개 서비스 공용 멀티스테이지 Dockerfile (로컬 compose · 배포 공용)
│   └── python/Dockerfile   combination-service Dockerfile (빌드 시 pytest, 로컬 compose · 배포 공용)
├── .github/workflows/      backend-ci, ai-ci, infra-validate, deploy(OIDC), pr-rules
└── .githooks/commit-msg    초기 클론 후 1회 활성화하는 커밋 메시지 규칙 훅
```

| 모듈명 | 유형 | 포트 | DB 스키마 | DB 계정 | Gateway 경로 | 담당자 |
| --- | --- | --- | --- | --- | --- | --- |
| `common` | Java 라이브러리 | - | - | - | - | `@JibeomRyu` `@DFRAKE` |
| `common-event` | Java 라이브러리 | - | - | - | - | 팀 확인 중 |
| `config-server` | Java | `8888` | - | - | - | `@DFRAKE` `@JibeomRyu` |
| `eureka-server` | Java | `8761` | - | - | - | `@DFRAKE` `@JibeomRyu` |
| `gateway` | Java | `8080` | - | - | 아래 6개 경로 라우팅 | `@DFRAKE` `@JibeomRyu` |
| `identity-service` | Java | `8081` | `identity` | `identity_svc` | `/api/v1/auth/**`, `/api/v1/users/**` | `@yejun05011` |
| `catalog-service` | Java | `8082` | `catalog` | `catalog_svc` | `/api/v1/products/**` | `@yejun05011` `@JibeomRyu` |
| `preference-service` | Java | `8084` | `preference` | `preference_svc` | `/api/v1/onboarding/**`, `/api/v1/allergens/**`, `/api/v1/preferences/**`, `/api/v1/home/**`, `/api/v1/wishes/**`, `/api/v1/seasonings/**` | `@JibeomRyu` |
| `combination-service` | Python 3.11 FastAPI | `8085` | `combination` | `combination_svc` | `/api/v1/ai-shopping/**`, `/api/v1/combinations/**` | `@kangtaee` `@ljw2869` |
| `order-service` | Java | `8086` | `orders` | `orders_svc` | `/api/v1/cart/**`, `/api/v1/orders/**`, `/api/v1/my-combinations/**` | `@koreannewB` |
| `community-service` | Java | `8087` | `community` | `community_svc` | `/api/v1/feeds/**`, `/api/v1/hashtags/**` | `@Hamsukwon` |

## 5분 로컬 실행 가이드

사전 준비: **JDK 17 (Temurin 권장)**, **Docker Desktop**, **Python 3.11** (AI 작업 시). Windows에서는 아래 명령을 **Git Bash**나 **WSL**에서 실행합니다(PowerShell · 명령 프롬프트에서는 그대로 동작하지 않습니다).

1. Git 훅 활성화 및 로컬 compose 환경변수 파일 생성 (비밀번호 8개와 JWT 서명 키, 내부 API 공유 키, 검색 서명 키를 랜덤으로 채움, 이미 있으면 멈춤)
   ```bash
   git config core.hooksPath .githooks
   infra/local/scripts/init-env.sh
   ```
2. 로컬 PostgreSQL 18 + Valkey 8.1 실행

   전체를 띄우기 전에 `infra/local/.env`의 `GOOGLE_CLIENT_ID`와 `GOOGLE_CLIENT_SECRET`을 채웁니다. 비어 있으면 identity-service가 시작하지 않습니다. Google 로그인을 쓰지 않으면 `local` 같은 아무 값이나 넣어도 됩니다.
   ```bash
   cd infra/local
   docker compose up -d postgres valkey          # DB · 캐시만
   docker compose --profile all up -d --build    # 전체 MSA (config · eureka · gateway · 업무 서비스 6개)
   ```
   최초 기동 시 `infra/local/db/init/01-schemas.sh`가 `.env`의 비밀번호 환경변수로 6개 스키마와 서비스별 최소 권한 계정을 자동 생성합니다. 모든 로컬 포트는 `127.0.0.1`로만 바인딩되며, `.env`에 DB/Valkey 비밀번호가 누락되면 즉시 실패(fail-fast)합니다. 서비스 하나만 띄우려면 `--profile identity`처럼 고릅니다. 자세한 내용은 [`infra/local/README.md`](infra/local/README.md)를 봅니다.
3. Java 전체 빌드 및 테스트 확인
   ```bash
   ./gradlew build
   ```
4. AI 조합 서비스 (`combination-service:8085`) 테스트 및 실행
   ```bash
   cd combination-service
   cp .env.example .env
   python3.11 -m venv .venv && source .venv/bin/activate
   pip install -r requirements.txt pytest pytest-asyncio
   pytest -v
   uvicorn app.main:app --reload --port 8085
   ```
5. Java 서비스 실행 (전체 MSA 기동 순서: `config-server` -> `eureka-server` -> `gateway` -> 각 비즈니스 서비스)

   비밀번호와 키는 직접 치지 않고 `infra/local/.env`에서 읽습니다. 레포 맨 위에서 실행합니다.
   ```bash
   # 단일 비즈니스 서비스만 빠르게 실행할 때 (Eureka 없이 단독 실행, postgres · valkey는 먼저 띄워 둡니다)
   (set -a; . infra/local/.env; EUREKA_CLIENT_ENABLED=false DB_PASSWORD=$IDENTITY_DB_PASSWORD ./gradlew :identity-service:bootRun)

   # MSA 전체 순서대로 실행할 때 (각 터미널에서 순차 실행)
   ./gradlew :config-server:bootRun
   ./gradlew :eureka-server:bootRun
   (set -a; . infra/local/.env; ./gradlew :gateway:bootRun)
   (set -a; . infra/local/.env; DB_PASSWORD=$IDENTITY_DB_PASSWORD ./gradlew :identity-service:bootRun)
   ```
   다른 서비스의 변수 이름은 [`docs/개발환경.md`](docs/개발환경.md) 5절에 있습니다.
6. 헬스 체크 확인 (4 · 5번처럼 직접 실행했을 때. compose로 띄운 서비스는 `http://localhost:8080/actuator/health`와 `docker compose --profile all ps -a`로 봅니다)
   ```bash
   curl http://localhost:8081/actuator/health
   curl http://localhost:8085/health
   curl http://localhost:8085/metrics
   ```

## 트래픽 흐름 및 아키텍처 요약

```text
[Client]
   └─ HTTPS ─> CloudFront
                 ├─ /*       ─> S3 (프론트엔드 정적 자산, OAC 버킷 정책)
                 └─ /api/*   ─> VPC Origin ─> 비공개 ALB ─> gateway (8080, 단일 진입)
                                                              ├─ /api/v1/auth/**, /api/v1/users/**                                    -> identity-service (8081)
                                                              ├─ /api/v1/products/**                                                  -> catalog-service (8082)
                                                              ├─ /api/v1/{onboarding,allergens,preferences,home,wishes,seasonings}/** -> preference-service (8084)
                                                              ├─ /api/v1/ai-shopping/**, /api/v1/combinations/**                      -> combination-service (8085, NAT 경유 OpenAI/Cloudflare AI)
                                                              ├─ /api/v1/cart/**, /api/v1/orders/**, /api/v1/my-combinations/**       -> order-service (8086)
                                                              └─ /api/v1/feeds/**, /api/v1/hashtags/**                                -> community-service (8087)
```

- **상시 스택**: AWS 서울(`ap-northeast-2`)에 8개 ECS Fargate 서비스(Config와 Eureka는 한 서비스), RDS PostgreSQL 18(6개 스키마), ElastiCache Valkey 8.1(TLS), Cloud Map(`yorijori.internal`)을 Terraform(`infra/aws/`)으로 관리합니다. 코드는 ① 기초(VPC · 보안 그룹 · ECR · Secrets Manager · GitHub OIDC · Cloud Map), ② 데이터(RDS · Valkey · RDS 켜기/끄기 예약), ③ 실행(ECS · ALB · CloudFront · NAT)으로 나뉘며, ②와 ③은 `data_stage_enabled`와 `run_stage_enabled`를 켜야 만들어집니다. 모니터링 서비스는 아직 없습니다.
- **비용 절감 스케줄**: EventBridge Scheduler가 평일 `08:40 KST`에 RDS와 NAT를 켜고 `18:10 KST`에 끕니다(휴강 · 공휴일 제외, Valkey 8.1은 상시 과금). ECS 태스크는 EventBridge가 `08:45~08:55 KST`에 1개로 늘리고, GitHub Actions의 `night-down`이 `18:00 KST`에 0개로 줄입니다. `morning-up`은 아침 켜기의 예비입니다(GitHub Actions 예약은 저장소 변수 `ECS_SCHEDULE_ENABLED`가 `true`일 때). `18:05 KST`에 EventBridge가 한 번 더 0개로 줄입니다.

## 관련 문서

- [AGENTS.md](AGENTS.md): AI 도구용 안내. pull한 뒤 "AGENTS.md 보고 내 로컬 설정 맞춰 줘"라고 요청하면 됩니다.
- [docs/개발환경.md](docs/개발환경.md): JDK 17, Python 3.11, Docker Compose, Terraform, Git 훅 상세 안내
- [docs/협업규칙.md](docs/협업규칙.md): 팀 공통(FE/BE/AI/Infra) 이슈, 브랜치, 커밋, PR, 코드 리뷰 규칙
- [infra/aws/README.md](infra/aws/README.md): AWS 서울(`ap-northeast-2`) Terraform IaC 구성 및 적용 절차
