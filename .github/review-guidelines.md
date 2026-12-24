# 백엔드 코드 리뷰 가이드라인

리뷰할 때 참고하는 팀 규칙입니다. 저장소 문서와 코드, PR 리뷰에서 합의한 내용만 적고 끝에 근거를 붙입니다. 시크릿 노출, 인증 우회, SQL 인젝션 같은 보안 결함은 아래 예외보다 항상 우선합니다.

## 인증과 사용자 식별

- Access Token은 `gateway`의 `GatewayAuthenticationFilter`에서만 검증한다. 하위 서비스가 JWT를 다시 검증하지 않는 것은 의도한 구조다. (`GatewayUserIdFilter` 주석)
- Gateway는 외부에서 온 `X-User-Id`와 `Authorization` 헤더를 지우고, 검증한 토큰의 subject를 `X-User-Id`로 넘긴다. (`GatewayAuthenticationFilter`)
- 서비스는 본문이나 경로의 `userId`를 믿지 않고 `X-User-Id`만 쓴다. 헤더가 없을 때 쓰는 기본 사용자 ID는 `local`, `sandbox` 프로파일에서만 허용한다. (order `CurrentUser`)
- 서비스 간 내부 API(`/internal/**`)는 Gateway 밖으로 열지 않는다. (`PathGuardFilter`)

## API 규격

- 외부 API 경로는 `/api/v1/**`이고 README의 서비스별 라우트와 맞아야 한다. (README)
- 응답은 `common`의 `ApiResponse`(`success`, `data`, `error`)와 `ErrorResponse`(`code`, `message`)를 쓴다. 오류 응답에 `traceId`를 넣지 않는다. (PR #32, #50)
- 응답과 이벤트의 시각은 ISO-8601 UTC 초 단위다. 예: `2026-12-19T02:25:26Z` (order `Times`)
- 공통 예외는 `CommonExceptionHandler`가 처리한다. 서비스의 예외 처리기가 4xx를 500으로 바꾸거나 405의 `Allow` 같은 헤더를 빠뜨리지 않아야 한다. (`CommonExceptionHandler`, PR #107)

## DB와 비밀값

- 서비스마다 자기 스키마와 `<스키마>_svc` 계정만 쓴다. 스키마 변경은 Flyway 마이그레이션으로 하고 `ddl-auto`는 `validate`를 유지한다. (README, 협업규칙)
- 마이그레이션에 `CREATE SCHEMA`가 없는 것은 의도한 구조다. 스키마와 계정은 `infra/local/db/init/01-schemas.sh`가 만든다. (PR #32)
- 비밀값에는 기본값을 두지 않고, 없으면 바로 실패하게 한다. 로컬 포트는 `127.0.0.1`에만 연다. (README, PR #13)
- 의존성 버전은 `gradle/libs.versions.toml`에서 관리한다. (PR #21)

## 외부 호출과 이벤트

- 다른 서비스 조회는 5xx와 타임아웃만 한 번 다시 시도하고 4xx는 다시 시도하지 않는다. (order `RemoteCall`)
- DB와 Valkey 연결, readiness 점검에는 타임아웃을 명시한다. (PR #107)
- `combination-service`에서 `create_app(Settings(...))`로 넘긴 설정은 인증뿐 아니라 DB와 Valkey 점검까지 같은 인스턴스에 적용돼야 한다. 전역 설정을 따로 읽으면 결함이다. (PR #107)
- 이벤트는 Redis Streams로 보내고 봉투는 `eventId`, `eventType`, `aggregateType`, `aggregateId`, `aggregateRevision`, `schemaVersion`, `occurredAt`, `payload` 8개 필드다. 발행은 `outbox_event`, 중복 제거는 받는 쪽의 `eventId` 기준이다. (order `OutboxPublisher`)

## 심각도

- 버그, 보안, 데이터 정합성, 빌드 실패만 Critical이나 Major로 올린다. 취향이나 제안은 올리지 않는다. (협업규칙 리뷰)
- PR 본문에 적힌 분할 범위와 알려진 한계, 스레드에서 의도라고 답한 내용은 다시 지적하지 않는다.
