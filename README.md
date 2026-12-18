# 요리조리 Backend

LG CNS AM Inspire Camp 6기 최종 프로젝트 4조(리테일 도메인) **요리조리** 백엔드 멀티모듈 저장소입니다.

> **한 줄 소개**: 먹을 상황(TPO)은 있지만 무엇을 얼마에 살지 정하기 어려운 사용자를 위해, 상황 기반 메인 요리와 장기 스와이프 취향이 반영된 간식/음료 조합을 이산 금액 슬라이더로 조절해 장바구니에 담는 개인화 커머스 백엔드입니다.

## 기술 스택

| 영역 | 확정 스택 | 비고 |
| --- | --- | --- |
| 언어 | Java 17 (Temurin) | `combination-service`만 Python 3.11 (추후 AI 단계 추가) |
| 프레임워크 | Spring Boot 4.1.3 / Spring Cloud 2025.1.5 | Gateway, Eureka, Config, OpenFeign, Resilience4j |
| 빌드 | Gradle 9.8.2 (Wrapper) | Java 전체 서비스를 단일 Gradle 멀티 프로젝트로 빌드 |
| 데이터베이스 | PostgreSQL 18 | 단일 인스턴스 내 서비스별 스키마 6개 및 전용 계정(`<스키마>_svc`) |
| 마이그레이션 | Flyway + JPA `ddl-auto: validate` | `src/main/resources/db/migration/V1__init.sql`부터 버전 관리 |
| 캐시 / 메시징 | Valkey 8 (Redis 호환) | 캐시 및 Redis Streams (Kafka 미사용) |
| 동기 통신 | OpenFeign + Eureka (`lb://서비스명`) + Resilience4j | 새 동기 호출 추가 전 인프라 담당자와 협의 |

## 모듈 구성

```text
yorijori-backend/
├── common/               공통 응답(ApiResponse), 에러 모델(BusinessException), BaseTimeEntity
├── config-server/        Spring Cloud Config Server (8888)
├── eureka-server/        Netflix Eureka Discovery Server (8761)
├── gateway/              Spring Cloud Gateway WebFlux (8080)
├── identity-service/     회원 / 인증 (8081)
├── catalog-service/      카테고리 / 상품 (8082)
├── preference-service/   취향 / 스와이프 카드 (8084)
├── order-service/        장바구니 / 주문 (8086)
├── community-service/    커뮤니티 (8087)
├── docker/postgres/      로컬 PostgreSQL 18 스키마 및 계정 초기화 SQL
├── docker-compose.local.yml
└── .githooks/commit-msg  초기 클론 후 1회 활성화하는 커밋 메시지 규칙 훅 (git config core.hooksPath .githooks)
```

| 모듈명 | 유형 | 포트 | DB 스키마 | DB 계정 | Gateway 경로 | 담당자 |
| --- | --- | --- | --- | --- | --- | --- |
| `common` | Java 라이브러리 | - | - | - | - | `@JibeomRyu` `@DFRAKE` |
| `config-server` | Java | `8888` | - | - | - | `@DFRAKE` `@JibeomRyu` |
| `eureka-server` | Java | `8761` | - | - | - | `@DFRAKE` `@JibeomRyu` |
| `gateway` | Java | `8080` | - | - | 아래 6개 경로 라우팅 | `@DFRAKE` `@JibeomRyu` |
| `identity-service` | Java | `8081` | `identity` | `identity_svc` | `/api/auth/**`, `/api/users/**` | `@yejun05011` |
| `catalog-service` | Java | `8082` | `catalog` | `catalog_svc` | `/api/categories/**`, `/api/products/**`, `/api/seller/**` | `@yejun05011` `@JibeomRyu` |
| `preference-service` | Java | `8084` | `preference` | `preference_svc` | `/api/preferences/**`, `/api/cards/**` | `@JibeomRyu` |
| `order-service` | Java | `8086` | `orders` | `orders_svc` | `/api/cart/**`, `/api/orders/**` | `@koreannewB` |
| `community-service` | Java | `8087` | `community` | `community_svc` | `/api/community/**` | `@Hamsukwon` |
| `combination-service` *(예정)* | Python 3.11 FastAPI | `8085` | `combination` | `combination_svc` | `/api/combinations/**` *(라우트/스키마 예약)* | `@kangtaee` `@ljw2869` |

## 5분 로컬 실행 가이드

사전 준비: **JDK 17 (Temurin 권장)**, **Docker Desktop**

1. 환경변수 파일 생성 (필요 시 수정)
   ```bash
   cp .env.example .env
   ```
2. 로컬 PostgreSQL 18 + Valkey 8 실행
   ```bash
   docker compose -f docker-compose.local.yml up -d
   ```
   최초 기동 시 `docker/postgres/init.sql`이 6개 스키마와 서비스별 최소 권한 계정을 자동 생성합니다.
3. 전체 빌드 및 테스트 확인
   ```bash
   ./gradlew build
   ```
4. 서비스 실행 (전체 MSA 기동 순서: `config-server` -> `eureka-server` -> `gateway` -> 각 비즈니스 서비스)
   ```bash
   # 단일 비즈니스 서비스만 빠르게 실행할 때 (Eureka 없이 단독 실행)
   EUREKA_CLIENT_ENABLED=false ./gradlew :identity-service:bootRun

   # MSA 전체 순서대로 실행할 때 (각 터미널에서 순차 실행)
   ./gradlew :config-server:bootRun
   ./gradlew :eureka-server:bootRun
   ./gradlew :gateway:bootRun
   ./gradlew :identity-service:bootRun
   ```
5. 헬스 체크 확인
   ```bash
   curl http://localhost:8081/actuator/health
   ```

## 추후 추가 예정 영역

- **AI 조합 서비스 (`combination-service`, Python 3.11 / FastAPI, 포트 `8085`)**: 현재 저장소에는 Gateway 라우팅(`/api/combinations/**`)과 PostgreSQL 스키마(`combination` / `combination_svc`)만 예약되어 있으며, AI 구현 단계에서 연동합니다.
- **AWS 운영 인프라 (Terraform / ECS Fargate / ECR OIDC / RDS / ElastiCache)**: 로컬 Docker Compose 기반 개발이 안정화된 이후 별도 작업으로 구성합니다.

## 관련 문서

- [docs/architecture/backend-repo-structure.excalidraw](docs/architecture/backend-repo-structure.excalidraw): 한눈에 보는 요리조리 백엔드 레포 폴더·모듈 구조도 (빌드, 공통/MSA 코어, 서비스 내부 패키지, 로컬/협업, 추후 확장)
- [docs/architecture/backend-setup-overview.excalidraw](docs/architecture/backend-setup-overview.excalidraw): 백엔드 MSA · 프론트 · 추후 AI/AWS 인프라 연동 및 GitHub 협업 흐름도 (Excalidraw / Orca 에디터에서 바로 열기 가능)
- [docs/개발환경.md](docs/개발환경.md): JDK 17, IntelliJ, Docker, Git 훅, 로컬 실행 상세 안내
- [docs/협업규칙.md](docs/협업규칙.md): 팀 공통(FE/BE) 이슈, 브랜치, 커밋, PR, 코드 리뷰 규칙
