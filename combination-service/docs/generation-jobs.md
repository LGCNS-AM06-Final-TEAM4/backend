# 2.5.5 조합 생성 작업 접수·상태 조회·취소

이슈 #129의 CMB-010 접수와 CMB-006 상태 조회를 다룬다. 계산은 #128의 계산기를 사용한다.

## 요청과 상태 조회

```http
POST /api/v1/combinations
Idempotency-Key: 123e4567-e89b-42d3-a456-426614174000
Content-Type: application/json

{"requestId":"request-sample-001","eventCardId":"card-sample-001"}
```

처음 접수한 경우 HTTP 202:

```json
{"success":true,"data":{"jobId":"작업 UUID","status":"RUNNING"},"error":null}
```

```http
GET /api/v1/ai-shopping/jobs/작업-UUID
```

완료 후 HTTP 200:

```json
{"success":true,"data":{"jobId":"작업 UUID","type":"COMBINATION","status":"SUCCEEDED","stage":"SETTING_CARDS","requestId":"request-sample-001","eventCardId":"card-sample-001","resultId":"조합 UUID","errorCode":null},"error":null}
```

`resultId = calculated_combination.id = CMB-011의 combinationId`다.
#195의 카드 생성 API가 반환한 jobId도 같은 경로로 조회한다. 카드 작업은 `EVENT_CARDS` 유형과 `SETTING_CARDS` 단계를 반환하며 `eventCardId`와 `resultId`는 null이다. 카드는 요청별 카드 조회 API에서 읽는다.
카드 실행이 실패했거나 실행 기한이 지나면 `FAILED / EVENT_CARD_GENERATION_FAILED`로 조회된다. 장보기 요청이 만료된 카드 작업은 404를 반환한다.
처음 접수·대기 시에도 공개 상태는 명세에 맞춰 RUNNING이다. 내부 선점 여부는 토큰으로 구분한다.

작업 취소는 `DELETE /api/v1/ai-shopping/jobs/{jobId}`(CMB-007)다. 자세한 동작은 [취소 문서](event-cancel.md)에 있다.

## 인증과 입력 공급자

공통 API의 `owner(request)`, `command(request)`와 게이트웨이 신뢰 설정을 사용한다.

카드/확정 조건 공급자는 `SnapshotProvider.resolve(db, owner_id, request_id, event_card_id)` 경계로 분리했다.
`CardSnapshots`(`app/services/generation_input.py`)가 접수와 같은 트랜잭션에서 `selected_card`로 요청 행을 잠그고
소유자·확정 여부·현재 카드를 확인한 뒤 스냅샷을 만든다. 작업이 커밋될 때까지 조건을 바꿀 수 없다.

레시피와 상품은 `RecipeInputs.build(card, conditions, mode)`가 공급한다. API와 워커는 `app/services/generation_sources.py`에서 같은 순서로 고른다.

- `GENERATION_DATA_PATH`가 있으면 실제 레시피와 Catalog 상품을 쓴다. 자세한 내용은 [generation-data.md](generation-data.md)에 있다.
- 없고 `GENERATION_SAMPLE_DATA=true`일 때만 `app/sample_data/generation.json`을 쓴다. 로컬 Compose는 기본으로 켠다.
- 둘 다 없는 것이 기본값이고, 이때 CMB-010은 503 GENERATION_INPUT_NOT_READY를 반환한다. 배포 환경에서는 샘플을 켜지 않는다.
- 샘플에서는 요청한 요리가 없거나 제외 조건 때문에 만들 수 없으면 다른 요리로 바꾸지 않고 같은 503을 반환한다.
  요리를 말하지 않았으면 카드 유형별 기본 요리를 쓴다. 제외·알레르기와 일치하는 재료는 빼고,
  제외한 요리는 고르지 않는다. 고를 수 있는 요리가 없으면 같은 503이다.
- 예산과 조리 시간은 아직 계산에 반영하지 않는다. 보유 조미료는 worker가 실행할 때 취향 API(PREF-I01)에서 읽어 구매 목록에서 뺀다. 조회가 실패하거나 15초를 넘으면 빼지 않고 모두 산다.
- 샘플 상품 ID는 `SAMPLE-`로 시작한다. CMB-011은 이 상품만 샘플 가격으로 보여 주고 나머지는 Catalog에서 조회한다.
  EVT-005 DRAFT에도 이 ID가 들어가므로 order-service의 Catalog 조회에서는 없는 상품이다.

클라이언트는 사용자, 가격, 포장 용량, 레시피 입력, 역할을 보내지 않는다. 본문에는 두 ID만 허용한다.

공급자 스냅샷에는 소유자, 요청/카드 ID, 확정 여부, 양수 conditionRevision,
동일한 cardConditionRevision, 유효 expiresAt, calculationInput, eventContext가 필요하다.
eventContext는 검증된 title, situationKey, mode(COOK/PREPARED), lineRoles(MAIN/SIDE),
선택 imageUrl 및 skuByProductId를 제공한다. 역할을 임의로 MAIN으로 채우거나 상품 ID를 SKU로 복사하지 않는다.
소유권 불일치는 EVENT_CARD_NOT_FOUND로 숨기고, 미확정/카드 버전 불일치는 CONDITIONS_NOT_CONFIRMED다.
조합 생성 접수는 EVT-005 소비 계약에 따라 사용자 ID를 64자로 제한한다. 공용 상태 조회는 게이트웨이의 128자 사용자 ID를 지원한다.

## 영속성과 멱등성

- 접수 트랜잭션에 작업, 사용자·작업 종류·멱등 키 유일 제약, 요청 본문, 확정 조건 버전 및 실행 스냅샷을 저장한다.
- 같은 사용자·키·본문은 성공/실패/취소 여부에 관계없이 기존 jobId와 **현재 상태**를 HTTP 202로 반환한다.
  JSON 필드 순서는 무관하다. 재전송은 공급자를 다시 조회하지 않아 이후 조건 변경이나 카드 만료에도 영향을 받지 않는다.
- 같은 키에 다른 본문은 HTTP 422 COMMAND_PAYLOAD_MISMATCH다(#107의 명령 계약과 일치).
  실패하거나 취소한 작업을 새로 실행하려면 새 멱등 키로 명시적인 새 요청을 보낸다.
- 공개 본문에 조건 버전 필드는 없다. 최초 접수 시 서버가 카드에 연결된 확정 버전을 고정한다.
  재전송을 새 조건으로 재해석하지 않는다. 새 버전 사용은 새 키로 접수한다.
- 작업/멱등 기록의 자동 정리는 이번에 도입하지 않는다. 보존 중 같은 키 재사용은 항상 기존 작업이다.
  향후 보관 정책을 정할 때 기록·결과·outbox의 참조 관계와 키 재사용 정책을 함께 정해야 한다.
- 다른 사용자와 없는 작업은 모두 HTTP 404 JOB_NOT_FOUND다.

작업 DB가 실행 대기열이다. 접수 후 프로세스가 종료되어도 별도 worker가 RUNNING 행을 찾는다.
`FOR UPDATE SKIP LOCKED`로 하나의 실행자만 선점하고 60초 임대와 시도별 UUID 토큰을 사용한다.
임대가 만료되면 다른 worker가 재선점할 수 있다. 오래된 토큰으로 성공·실패를 기록할 수 없다.
최대 3회 선점 후에도 끝나지 않으면 EXECUTION_RETRY_EXHAUSTED로 실패 처리한다.
실행 중인 worker는 20초마다 선점 토큰을 확인하고 임대를 갱신한다.
후보 조회를 포함한 계산에 120초 상한을 적용한다. 계산 시간을 초과하면 임대 갱신을 마치고 작업을 실패로 기록한다.

SUCCEEDED 계산이며 구성 항목이 있을 때만 결과·EVT-005 DRAFT outbox·작업 성공 상태를
하나의 DB 트랜잭션에 커밋한다. 결과 또는 outbox 저장 실패 시 모두 롤백한다.
별도 트랜잭션으로 실패를 기록하고, 그 기록도 실패하면 임대 만료 후 복구한다.
작업당 결과 및 논리 이벤트는 DB UNIQUE 제약으로 각 1개다.

앱의 공용 outbox 발행기는 DB 트랜잭션 밖에서 XADD를 수행하고 발행 완료를 기록한다.
전달 후 DB 커밋 전에 종료되면 동일 eventId로 재전송한다. 소비자의 eventId 중복 제거가 필요하며
정확히 한 번 전달을 보장하지 않는다. order-service 소비 완료는 SUCCEEDED 조건이 아니다.
스트림 이름·eventType은 팀 합의 설정을 명시적으로 전달하며 새 값을 하드코딩하지 않는다.
재전송 대상 메시지가 잘렸다면 운영자가 해당 outbox 행의 published_at을 NULL로 되돌려 같은 eventId를 재발행할 수 있다.

## 계산 결과와 실패 코드

| 계산/저장 결과 | 작업 상태와 코드 |
| --- | --- |
| SUCCEEDED + 비어 있지 않은 items | SUCCEEDED, resultId=combinationId |
| PARTIAL, 후보 0건·미매핑, [수량 정책](quantity-policy.md)이 1개 구매를 막은 재료 포함 | FAILED / COMBINATION_INCOMPLETE |
| 카탈로그 미준비·버전 불일치 등 FAILED | FAILED / 계산 error.code 보존 |
| 모든 재료가 보유 조미료 | 살 것이 없어지므로 빼지 않고 모두 구매 |
| 필수 역할·이벤트 한도 문제 | FAILED / DRAFT_CONTEXT_INVALID |
| 간식·음료 추천만 실패 | SUCCEEDED, 메인만 저장([규칙](personalized-side-reasons.md)) |
| 후보 조회를 포함한 계산 시간 초과 | FAILED / COMBINATION_EXECUTION_TIMEOUT |
| 계산 예외·결과/outbox 저장 실패 | FAILED / COMBINATION_EXECUTION_FAILED |

PARTIAL/FAILED 계산의 상세 unresolved·제외 이유는 비공개 diagnostics에 보존한다.
공개 상태 조회에는 오류 코드만 노출한다. 내부 예외 문자열은 노출하지 않는다.
`allergyAssessment`는 저장된 계산 결과에 유지한다. 샘플은 `NOT_PERFORMED`, 실제 데이터에서 알레르기 조건이 있으면
`DECLARED_LABELS_ONLY`다. 어느 쪽도 알레르기 안전성 판정이 아니다.

## DB와 실행

`apply.psql`은 #195의 `007_event_cards.sql` 다음에 `008_generation_jobs.sql`을 실행한다.
기존 Java 서비스의 Flyway 버전과 섞지 않는다. 앱 startup에서 create_all하지 않는다.
배포 전 combination 스키마에 적용하고 성공 이력을 배포 절차에서 관리해야 한다.
새 테이블은 `ai_generation_job`과 `calculated_combination`이다. 초기 DRAFT는 기존 `combination.outbox_event`에 기록한다.
008은 이전 브랜치에서 저장한 DRAFT가 있으면 이벤트 ID와 발행 상태를 그대로 보존해 공용 outbox로 옮긴다.
기존 DB 정본의 레거시 조합 테이블과 통합/이름 변경은 인프라·ERD 담당자 확인 후 별도 마이그레이션으로 한다.
스키마와 연결 사용자 설정은 기존 Settings를 그대로 사용한다. 개발/운영 DB에 테스트 DDL을 실행하지 않는다.

이미지의 app 디렉터리에 worker 진입점이 있으므로 동일 이미지에서 별도 프로세스/태스크로 실행할 수 있다.

```bash
python -m app.workers.generation --candidate-factory app.services.generation_sources:create_candidates
```

로컬 Compose의 `combination-worker`도 같은 명령을 쓴다. 가상 공급자를 운영 기본값으로 배포하지 않는다.
`GENERATION_DATA_PATH`가 비어 있고 `GENERATION_SAMPLE_DATA=false`면 이 워커는 작업을 가져가지 않고 오류를 남긴 뒤 바로 종료한다.
경로만 확인하고 파일은 읽지 않는다. 계산에 필요한 값은 접수할 때 작업에 고정되어 있고, 파일을 읽지 못하면 API가 접수를 503으로 막는다.
생성 worker는 `--once`를 지원한다.
기존 공용 Dockerfile 및 ECR 배포 설정은 변경하지 않았다. worker 태스크 배포와 운영 공급자 연결은 별도 연동이 필요하다.

## 검증

```bash
python -m pytest -v
```

기능 테스트는 가상 카드·조건과 #128의 고정 후보 및 **실제 계산기**로 7,500원 조합을 검증한다.
SQLite 기반 테스트만으로 PostgreSQL 동시성 검증을 통과했다고 보지 않는다.
별도 PostgreSQL CI는 Python 3.11, 실제 V1 SQL, 서로 다른 세션의 동시 접수/실행,
오래된 실행자 차단, 취소와 완료의 경합 및 outbox 저장 실패 롤백을 검증한다. 테스트마다 임시 스키마를 만들고 정리한다.

```powershell
# 테스트 전용 DB에만 설정. 생성/삭제 권한이 있는 별도 계정을 사용한다.
$env:GENERATION_TEST_DATABASE_URL = 'postgresql+psycopg://TEST_USER:TEST_PASSWORD@localhost:5432/TEST_DB'
$env:GENERATION_REQUIRE_POSTGRES = '1'
python -m pytest tests/test_generation_postgres.py -v
```

일반 빌드에 PostgreSQL 주소가 없으면 해당 통합 테스트만 skip한다.
전용 CI에서는 주소 누락이 실패이므로 통합 테스트가 조용히 생략되지 않는다.
권한·멱등성·장애 복구·Order 연동까지 확인한 결과는 [테스트 결과서](integration-test-report.md)에 있다.

2026-12-23 로컬 검증: 별도 Python 3.11.18 환경과 임시 PostgreSQL 17.2에서
전체 pytest 109개 및 하위 검증 138건 통과(통합 테스트 4개 포함, skip 없음),
Node 출력 복구 테스트 7개 통과, 변경 Python 파일 Ruff 검사 통과.
Starlette TestClient의 httpx 사용에 대한 의존성 경고 1건이 있으며 테스트 실패는 아니다.
공용 Docker 이미지 빌드와 ECR/worker 태스크 배포는 이번 실행 환경에서 수행하지 않았다.

PR에는 `Closes #129`, #128 병합 반영, 검증 결과, #107 및 실제 카드 공급자 연결 상태를 명시한다.
이 PR만으로 취소를 포함한 WBS 2.5.5 전체를 완료 처리하지 않는다.
