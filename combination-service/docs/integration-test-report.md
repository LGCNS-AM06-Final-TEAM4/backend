# 조합 서비스 단위·연동 테스트 결과서 (2.5.11)

2026-12-26, `develop` `58836ea`에 이 문서와 함께 추가한 테스트를 더해 로컬에서 확인했다.
AWS에서만 확인할 수 있는 항목은 실행하지 않았고 [ECS 배포 후 확인할 것](#ecs-배포-후-확인할-것)에 남겼다.

| 항목 | 결과 | 확인 방법 |
|---|---|---|
| 권한 (401·403) | 통과 | 자동 테스트 |
| 멱등성·동시 요청 | 통과 (#221 수정 및 회귀 테스트 추가 완료) | 자동 테스트, PostgreSQL 18 |
| 실패 복구 | 통과 | 자동 테스트와 실제 프로세스 |
| 저장 이벤트·스냅샷 → Order | 통과 | 실제 프로세스 |
| ECS 배포 | **실행하지 않음** | 배포 후 확인 |

전체 테스트: `pytest` 784개 통과, 2개 건너뜀(비공개 상품 ZIP이 필요한 1개, 공통 API 테스트로 대체된 1개), 실패 0개.

## 권한

`tests/test_api_access.py`는 API 목록을 앱에서 직접 읽는다. 새 API를 추가하고 분류하지 않으면 테스트가 실패한다.

- 로그인: 사용자 API 17개는 `X-User-Id`가 없거나, 형식이 틀리거나, 두 개이거나, Gateway를 신뢰하지 않는 설정이면 모두 401이다.
- 내부 API: `X-Internal-Key`가 없거나 틀리면 401이다. 서버에 키가 설정되지 않았거나 예시 값이어도 401이다.
- 다른 사용자: 아래와 같이 거부하고, 저장된 요청·작업·조합·이벤트는 바뀌지 않는다.

| API | 다른 사용자의 요청 |
|---|---|
| `GET /ai-shopping/requests/{id}`, `PATCH …/conditions`, `POST·GET …/event-cards` | 403 `FORBIDDEN` |
| `POST /combinations` | 404 `EVENT_CARD_NOT_FOUND` (존재 여부를 숨김) |
| `GET·DELETE /ai-shopping/jobs/{id}` | 404 `JOB_NOT_FOUND` (존재 여부를 숨김) |
| `GET·PATCH /combinations/{id}`, `PUT …/saved` | 403 `FORBIDDEN` |
| `GET …/items/{itemId}/alternatives`, `GET …/addable-products` | 403 `FORBIDDEN` |
| `PUT …/items/{itemId}/product`, `POST …/items`, `PATCH …/items/{itemId}` | 403 `FORBIDDEN` |
| `GET /internal/v1/combinations/{id}/snapshot?userId=` | 403 `FORBIDDEN` |

`POST /ai-shopping/requests`와 `POST /ai-shopping/transcriptions`는 새로 만드는 API라 다른 소유자가 없다.
로그인 없이 열리는 경로는 다음과 같다. API 문서에 나오지 않는 경로도 같은 테스트가 확인한다.

- 상태 확인: `/health`, `/actuator/health`, `/actuator/health/readiness`, `/api/v1/combinations/health`
- 지표: `/metrics`
- API 문서: `/docs`, `/docs/oauth2-redirect`, `/redoc`, `/openapi.json`

## 멱등성과 동시 요청

`tests/test_generation_postgres.py`가 실제 마이그레이션을 적용한 PostgreSQL에서 확인한다. PR마다 CI가 실행한다.

| 상황 | 결과 |
|---|---|
| 조건 확정, 카드 생성, 조합 접수, 저장을 각각 같은 키로 동시에 8번 요청 | 응답이 모두 같고 기본 인원 저장, 작업, SAVE 이벤트가 각각 1건 |
| 같은 내부 생성 요청을 동시에 4번 | 조합 1건, 이벤트 1건 |
| 같은 버전의 조합을 동시에 두 곳에서 편집 | 하나만 성공, 나머지는 409 |
| 저장과 편집이 동시에 발생 | 저장 상태를 잃지 않음 |

마지막 줄은 기존 테스트다. PostgreSQL 주소가 없어 CI에서 건너뛰던 테스트 2개(동시 편집, 내부 생성 재요청)는 이 파일로 옮겨 매번 실행된다.

## 실패 복구

| 상황 | 결과 |
|---|---|
| 계산 중인 worker 프로세스를 강제 종료 | 작업은 `RUNNING`으로 남고, 임대 60초가 지나 다른 worker가 완료 (실측 61초, 결과 1건) |
| 멈춘 작업이 있을 때 새 작업 접수 | 기다리지 않고 바로 처리 |
| Valkey 중단 중 저장 | 저장은 200, 이벤트는 DB에 대기. 다시 켜면 발행되고 Order에 반영 (실측 3.7초) |
| Order 중단 중 저장 | 저장은 200, 상세 조회는 조합에 저장된 상태로 응답. Order를 다시 켜면 반영 |
| PostgreSQL 중단 | 조회·저장은 503 `SERVICE_UNAVAILABLE`. 다시 켜면 API와 worker를 재시작하지 않아도 복구 |

worker 강제 종료는 `test_killed_worker_process_is_replaced_after_its_lease`로도 남겼다(대기 시간은 시계를 앞당겨 확인).

## 저장 이벤트와 스냅샷

조합 API, worker, order-service를 실제로 띄우고 PostgreSQL 18과 Valkey 8.1에 연결했다. 상품과 레시피는 가상 샘플이다.

| 확인 | 결과 |
|---|---|
| 생성된 조합 | Order에 임시 저장으로 반영, 상세 조회 `saved=false` |
| 이름 변경 (v2) | Order의 이름과 버전도 변경 |
| 저장 (같은 키로 3번) | SAVE 이벤트 1건, 약 1초 뒤 Order와 상세 조회 모두 `saved=true` |
| Order에 저장된 구성과 내부 스냅샷 | 상품·수량·역할이 모두 같음 |
| 같은 SAVE 이벤트를 3번 더 전달 | 모두 소비되고 한 번만 반영 |
| 저장 뒤 옛 버전의 DRAFT가 늦게 도착 | 저장 상태와 구성을 되돌리지 않음 |

이 절과 실패 복구의 실측은 일회성 스크립트로 확인했고 저장소에는 넣지 않았다.

## 발견한 것

이 작업에서는 고치지 않았다.

1. **#221 해결 완료.** `(owner, idempotency_key)` 단위 트랜잭션 직렬화(`pg_advisory_xact_lock`)와 Preference 호출 직전 영속 선점 테이블(`combination.ai_shopping_command_claim`, `migrations/011_shopping_command_claim.sql`)을 추가해 Preference 호출 전 기존 명령·선점을 재조회하도록 수정했고, `tests/test_generation_postgres.py`에 정순·역순·동시 재전송·503 응답 유실 후 타 요청 차단/동일 요청 재시도·412/409 버전 충돌 및 `dirty_count` 보존·DB 락 타임아웃(503)·병렬성 회귀 테스트를 추가했다.
   - **롤링 배포·Preference 활성화 가이드**: 배포 전 `migrations/apply.psql`(`011_shopping_command_claim.sql`)을 먼저 적용한다. `ai_shopping_command_claim`은 구버전이 읽는 `ai_shopping_command`와 분리되어 있어 구버전이 미완료 선점 행을 200으로 재생하지 않지만, 혼재 배포 중 구버전 인스턴스가 `pg_advisory_xact_lock` 없이 Preference를 호출하는 경합을 원천 차단하려면 **구버전 `combination-service` 인스턴스가 모두 종료된 뒤(신버전 단독 배포 완료 후)** Preference 실연동(`PREF-I02`)을 활성화하는 것을 권장한다.
   - **운영 DB 2초 타임아웃(`statement_timeout`/`lock_timeout`) 동작**: 운영 DB 연결(`app/core/database.py`)은 `statement_timeout=2000ms`로 설정되어 있으며, 동일 `(owner, idempotency_key)` 락 대기 중 타임아웃(`57014` `query_canceled` / `55P03` `lock_not_available`)이 발생하면 트랜잭션을 즉시 롤백하고 `503 SERVICE_UNAVAILABLE`를 반환한다(Preference 미호출). 클라이언트는 동일한 `Idempotency-Key`로 안전하게 재시도할 수 있다.
   - **후속 범위 분리**: Preference `412` 응답을 현재 `409 VERSION_CONFLICT`로 변환하는 `API-CMB-003`의 `409`→`412` 상태코드 정합화는 별도 후속 이슈 범위로 유지한다.
2. **Order가 응답하지 않으면 상세 조회가 약 4초 늦어진다.** 0.6초에서 4.6초가 됐다. ORD-I05를 2초씩 두 번 기다리기 때문이다. 로컬 Windows에서 잰 값이다.
3. **저장 직후 잠시 `saved=false`로 보일 수 있다.** 이벤트가 Order에 반영되기 전이며 #258에서 다룬다.

## ECS 배포 후 확인할 것

먼저 필요한 것이 `infra/aws`에 아직 없다.

- [ ] `combination-worker` 태스크 (명령은 [generation-jobs.md](generation-jobs.md#db와-실행)). 없으면 작업이 `RUNNING`에서 끝나지 않는다.
- [ ] 서비스 시작 전 `migrations/apply.psql` 실행
- [ ] 비공개 레시피 파일과 `GENERATION_DATA_PATH` (API와 worker 모두). 없으면 조합 접수가 503이다.

배포한 뒤 확인한다.

- [ ] `/actuator/health/readiness`가 200 (RDS와 TLS로 연결한 ElastiCache)
- [ ] Gateway를 거쳐 로그인 없이 부르면 401, 다른 사용자의 조합을 부르면 403
- [ ] 외부에서 넣은 `X-User-Id`를 Gateway가 지움
- [ ] Gateway로 `/internal/v1/**`를 부를 수 없음
- [ ] 카드 선택 → 접수 → `SUCCEEDED` → 상세 조회 → 저장 → 나만의 조합에 표시
- [ ] 계산 중 worker 태스크를 중지하면 새 태스크가 이어서 완료
- [ ] 새 버전을 배포하는 동안 접수된 작업이 유실되지 않음

## 다시 실행하기

```powershell
# 테스트 전용 PostgreSQL. 테스트마다 임시 스키마를 만들고 지운다.
$env:GENERATION_TEST_DATABASE_URL = 'postgresql+psycopg://TEST_USER:TEST_PASSWORD@localhost:5432/TEST_DB'
$env:GENERATION_REQUIRE_POSTGRES = '1'
python -m pytest
```
