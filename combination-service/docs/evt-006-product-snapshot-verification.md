# WBS 3.4.2 상품 변경 이벤트(`EVT-006`) 구독 및 상품 복사본 갱신 검증 리포트

2026-12-29, `origin/develop` (`a23abe3e`) 기준으로 `common-event`·`order-service`·`community-service`·`catalog-service`의 `EVT-006`(`ProductChanged`) 계약을 대조하고, `combination-service`의 상품 복사본(`combination.product_snapshot`)·중복 방지(`combination.inbox_event`)·Redis Streams 구독기를 구현한 뒤 PostgreSQL 18.7(`postgres:18`) 및 Valkey 8.1.13(`valkey/valkey:8.1`) 실통합 검증을 수행했다.

> [!IMPORTANT]
> **Catalog 실연동 미확인**: `origin/develop` (`a23abe3e`) 기준 `catalog-service`에는 `outbox_event` 테이블 DDL(`V2__catalog_schema.sql`)만 존재하고 `EVT-006`(`ProductChanged`) 발행 코드·`:common-event` 의존성·`events.*` 설정이 아직 구현되지 않았다(WBS 3.2.1 선행 작업). 따라서 본 검증은 `common-event` 공통 봉투 및 `order-service`·`community-service` 계약에 맞춘 테스트 이벤트를 실제 Valkey 8.1 스트림(`catalog-events`)에 직접 발행해 검증했으며, **`catalog-service` 실발행 연동은 추후 WBS 3.2.1 완료 후 별도 확인이 필요하다.**

---

## 요약

| 항목 | 결과 | 확인 방법 |
| --- | --- | --- |
| 계약 대조 (`common-event`·`order-service`·`community-service`·`catalog-service`) | 정합 확인 (`common-event/README.md` 장애 무한재시도·격리·보류 규격 완전 일치; `discountPrice=null` 폴백 및 `catalog-service` 미발행 현황 기록) | 소스·마이그레이션·테스트 전수 대조 |
| `migrations/013_product_snapshot_inbox.sql` + `apply.psql` | 2회 연속 멱등 실행 통과 (`origin/develop` `7d756a4` 동기화 시 `012_card_image.sql`과 번호 중복을 피해 `012`→`013`으로 조정; 동일 DDL 기준 PG 18.7 검증 완료) | Docker `postgres:18` (PostgreSQL 18.7) `psql` |
| `ruff check` (변경·신규 Python 파일 전체) | 통과 (0건) | `ruff check` |
| `git diff --check` | 통과 (0건) | `git diff --check` |
| `tests/test_evt006_product_snapshot.py` | **31 passed** (5.93s; 단위/SQLite·모의 재현 27건 + PG18·Valkey 8.1.13 실통합 4건) | Docker `postgres:18` + `valkey/valkey:8.1` |
| `tests/test_generation_postgres.py` (013 포함) | **36 passed** (64.44s, 동기화 전 `012` 번호 기준) | Docker `postgres:18` (PostgreSQL 18.7) |
| 전체 `pytest -q` 회귀 | **1676 passed, 2 skipped, 138 subtests passed** (116.59s) | `pytest -q` (PG18 + Valkey 8.1 연결) |
| 임시 컨테이너 및 Docker 정리 | `tmp-evt006-pg18`, `tmp-evt006-valkey81` 삭제 완료(잔존 0건) 및 `docker desktop stop` 완료 | `docker rm -f` + `docker ps -a` + `docker desktop stop` |
| `catalog-service` 실발행 실시간 연동 | **미확인 (WBS 3.2.1 미구현)** | 테스트 이벤트 직접 발행으로 대체 검증 |

---

## 1. 서비스 간 `EVT-006` 계약 대조 결과

### 공통 봉투 및 스트림 규격 (`common-event/README.md` 1·2·3·5·6절)

| 항목 | `common-event` 기준 | `combination-service` 구현 | 일치 여부 |
| --- | --- | --- | --- |
| Stream / `eventType` | `catalog-events` / `ProductChanged` (`README.md:315`) | `EVENT_CATALOG_STREAM=catalog-events`, `EVENT_CATALOG_EVENT_TYPE=ProductChanged` (`app/core/config.py:67-68`, 핸들러·소비자 공통 주입 `product_changed_handler.py:227-235, 336-352`, `event_consumer.py:167-171, 474-482`) | 일치 |
| Consumer Group / Consumer 이름 | 그룹 이름=`combination-service`, consumer 이름 그룹 고정 (`README.md:177, 318`) | `group=combination-service`, `consumer_name=combination-service` (`event_consumer.py:172-173`) | 일치 |
| Dead-letter 스트림 / 길이 상한 | `{stream}:{group}:dead`, `maxlen=1000` (`XADD MAXLEN ~`) (`README.md:72-73, 319`) | `catalog-events:combination-service:dead`, `maxlen=1000, approximate=True` (`event_consumer.py:174, 413-436`) | 일치 |
| 공통 봉투 8필드 검증 | `eventId`(<=64), `eventType`(<=100), `aggregateType`(<=60), `aggregateId`(<=64), `aggregateRevision`(int64), `schemaVersion`(<=30), `occurredAt`(ISO-8601 오프셋→UTC), `payload`(JSON 객체) (`EventEnvelope.java:16-90`) | `parse_event_envelope()`에서 8필드 엄격 검증 (`product_changed_handler.py:199-224`) | 일치 |
| `inbox_event` 키·스키마 | PK `(consumer_name, event_id)`, `source_service`, `aggregate_id`, `aggregate_revision`, `processed_at` (`EventInbox.java:29-40`) | `consumer_name='combination-service.EVT-006'`, 동일 6컬럼 + 집계 인덱스 (`migrations/013_product_snapshot_inbox.sql:1-12`) | 일치 |
| 장애 vs 영구 오류 vs 그 밖의 예외 | DB·Redis 장애는 횟수를 세지 않고 풀릴 때까지 재시도(뒤 이벤트 앞지름 금지); 봉투/JSON/UTF-8/`InvalidEventException`/제약 위반(중복 키 제외)은 즉시 격리; 그 밖의 예외는 `max-attempts`(기본 5) 후 격리 (`README.md:67, 118-120`, `Failures.java:20-35`) | `_is_outage()`는 횟수 미증가·pending 유지·배치 중단·복구까지 무한 재시도, `_is_permanent()`는 즉시 `:dead`+ACK, 그 밖의 예외는 `max_attempts` 후 `:dead`+ACK (`event_consumer.py:57-88, 336-373, 509-526`) | 일치 |
| 미지 `eventType` 처리 | `ignored`는 즉시 ACK, 미지 타입은 경고 후 `unknown-hold`(기본 30m) 동안 pending 유지 뒤 `:dead` 격리 + ACK (`EventStreamSubscriber.java:138-149, 166-175`) | 동일 로직 구현 (`event_consumer.py:321-334, 377-390`, 기본 1800초) | 일치 |
| 오류 격리 메시지 보안 | `InvalidEventException` 메시지만 유지, DB/런타임 예외는 예외 타입만 요약(행 값/PII 미노출, <=500자) (`Failures.java:38-46`) | `_error_summary()` 동일 정책 적용 (`event_consumer.py:90-103`) | 일치 |

### `order-service` vs `community-service` vs `combination-service` `ProductChanged` 페이로드 대조

| 항목 | `order-service` | `community-service` | `combination-service` 구현 | 비고 |
| --- | --- | --- | --- | --- |
| `products[]` 필수 조건 | 1건 이상 필수 (`ProductChangedEvent.java:44`) | 배열 필수 (`ProductChangedService.java:29`) | 1건 이상 배열 필수 (`product_changed_handler.py:257-259`) | 빈 배열 즉시 `:dead` + ACK |
| `source_revision` 역순 차단 | `EXCLUDED.source_revision > product_snapshot.source_revision` (`ProductSnapshotRepository.java:124, 169`) | `product_snapshot.source_revision < EXCLUDED.source_revision` (`ProductSnapshotRepository.java:52, 96`) | `ProductSnapshot.source_revision < excluded.source_revision` (`product_snapshot_repository.py:157, 197`) | 동일/구버전(`<=`) 무시 |
| `discountPrice=null` 시 판매가(`price_krw`) | `NULL` 유지 (`ProductSnapshotRepository.java:91`) | **`price`로 폴백** (`ProductSnapshotRepository.java:63`) | **`price`로 폴백** (`product_changed_handler.py:397-401`), `list_price_krw = price`, 원본은 `source_payload` 보존 | 3.4.2 요구사항 일치. Order와의 정책 차이는 4절 협의 항목 기록 |
| `DELETED` tombstone | 미존재 상품도 `name='(삭제된 상품)'`, `is_sold_out=TRUE`, `deleted_at=changedAt`로 INSERT; 기존 행은 `name` 유지 (`ProductSnapshotRepository.java:153-178`) | 동일 (`ProductSnapshotRepository.java:81-105`) | 동일 + `recommendable=FALSE` 명시 설정 (`product_snapshot_repository.py:163-200`) | 구버전 이벤트 부활 차단 |
| `CREATED`/`UPDATED` 부활 | `deleted_at = NULL` 복구 (`ProductSnapshotRepository.java:122`) | `deleted_at = NULL` 복구 (`ProductSnapshotRepository.java:50`) | `deleted_at = NULL` 복구 (`product_snapshot_repository.py:152`) | 더 큰 `source_revision`으로만 복구 |
| `categoryId`·`attributeIds`·`loadBatchId` | `Product` DTO 수신 후 `source_payload`에 보존 | `source_payload`에 보존 | 전용 컬럼(`category_id`, `attribute_ids`, `load_batch_id`) + `source_payload` 동시 저장 | 조합 조회 확장성 확보 |
| `catalog-service` 발행 구현 | - | 테스트 주석: `catalog-service의 발행(WBS 3.2.1)이 아직 없어 테스트가 직접 발행` (`ProductChangedEventTest.java:42`) | `catalog-service/build.gradle`에 `:common-event` 미연결, `ProductChanged` 발행 코드 부재 확인 | **Catalog 실연동 미확인** |

---

## 2. `combination-service` 구현 내역

1. **마이그레이션 & ORM 모델**:
   - `migrations/013_product_snapshot_inbox.sql`: `combination.inbox_event`, `combination.product_snapshot` 및 조회·집계 인덱스 3종 추가.
   - `migrations/apply.psql`: `to_regclass('combination.inbox_event') IS NULL OR to_regclass('combination.product_snapshot') IS NULL` 가드로 013 멱등 등록.
   - `app/models/product_snapshot.py` & `app/models/__init__.py`: `InboxEvent`, `ProductSnapshot` 정의(`JSON().with_variant(JSONB(), "postgresql")`로 PostgreSQL 18 `JSONB` 및 SQLite 테스트 동시 호환).
2. **스냅샷 영속·조회 계층 (`app/services/product_snapshot_repository.py`)**:
   - PostgreSQL `pg_advisory_xact_lock` + `INSERT ... ON CONFLICT ... RETURNING` 기반으로 드라이버 `rowcount` 편차 없이 PostgreSQL 18(`psycopg`)과 SQLite 모두에서 원자적 중복 감지 및 단조 증가(`source_revision`) 갱신을 보장.
   - `find_snapshot()`, `find_snapshots()` 조회 헬퍼 제공(`include_deleted=False` 기본 필터).
3. **EVT-006 검증·원자 핸들러 (`app/services/product_changed_handler.py`)**:
   - `parse_event_envelope()`, `parse_product_changed_event(..., expected_event_type=...)`로 DB 트랜잭션 진입 전 전체 봉투·페이로드·항목 검증 완료(비기본 `EVENT_CATALOG_EVENT_TYPE` 설정 시 소비자·핸들러 일치).
   - `ProductChangedHandler.handle_envelope()`가 단일 DB 트랜잭션에서 `inbox_event` 기록 → `products[]` 순차 반영 → `db.commit()` 수행. 중간 예외 발생 시 `db.rollback()`으로 `inbox_event`와 선행 반영 상품 전체를 롤백해 재처리 가능 상태 보장.
4. **Redis Streams 소비자 & Lifespan (`app/services/event_consumer.py`, `app/core/config.py`, `app/main.py`, `.env.example`)**:
   - `decode_responses=False` 원시 바이트 모드로 Redis Streams를 읽어 메시지 단위로 엄격 UTF-8 디코딩(`_decode_fields`)을 수행하므로, 비-UTF-8 바이트가 포함된 손상 엔트리가 들어와도 소비자 루프가 종료되지 않고 해당 메시지만 UTF-8 안전 치환 후 `:dead` 격리 + `XACK`하며 후속 정상 이벤트를 계속 처리한다(`event_consumer.py:112-140, 314-319, 460-467`).
   - 기동 시 `XGROUP CREATE catalog-events combination-service 0 MKSTREAM`(`BUSYGROUP` 무시) 및 `recover_pending`(`XREADGROUP 0`) 수행.
   - `reclaim_idle_pending()`은 `XAUTOCLAIM`이 빈 페이지(`entries=[]`)와 non-zero 다음 커서(`101-0` 등)를 반환해도 `"0-0"`에 도달할 때까지 커서를 유지·진행해 뒤쪽 pending 항목이 굶주리지 않으며, 순환 커서 가드로 무한 루프를 방지한다(`event_consumer.py:218-263`).
   - `_record_failure_attempt()`는 비장애 실패만 메모리 카운터(`in_memory`)로 집계해 DB·인프라 장애 중 누적된 Redis `XPENDING` 전달 횟수(`times_delivered`)가 비장애 오류 1회 시 조기 `:dead` 격리로 이어지지 않도록 방지한다(`event_consumer.py:392-398`).
   - 오류 처리 분류는 `common-event/README.md` 3절과 완전히 일치한다:
     - **인프라 장애(`_is_outage`: DB 연결 거절 `OperationalError`, `InterfaceError`, `DisconnectionError`, 풀 타임아웃, `RedisError`, `OSError` 등)**: 시도 횟수를 세지 않고 pending 보존, 배치 즉시 중단(뒤 이벤트 앞지름 방지), `retry_delay_seconds` 대기 후 복구까지 재시도.
     - **영구 오류(`_is_permanent`: `InvalidEventError`, UTF-8/JSON/스키마 오류, `DataError`, 중복 키 제외 `IntegrityError`)**: 즉시 `:dead` 격리 + `XACK`.
     - **그 밖의 비장애 예외(예: 예기치 못한 런타임 오류, 중복 키 경합)**: pending 유지·배치 중단 후 `XAUTOCLAIM` 재시도, `max_attempts`(기본 5회) 도달 시 `:dead` 격리 + `XACK`.
   - `Settings.should_start_event_consumer`: `EVENT_CONSUMER_ENABLED` 미지정(`None`) 시 명시적 Redis 설정(`REDIS_URL`, `REDIS_PASSWORD`, `REDIS_SSL`, 비기본 `REDIS_HOST`/`REDIS_PORT`)이 있는 환경(Docker Compose, AWS ECS, `.env`)에서만 자동 기동하고, Redis 미설정 단위 테스트에서는 기동하지 않아 기존 동작 영향 0건 보장.
   - `app/main.py` lifespan(`main.py:50-100`): 백그라운드 태스크에 완료 콜백(`add_done_callback`)과 종료 시 `asyncio.gather` 결과 점검을 연결해, 예외가 조용히 묻히지 않고 `ERROR` 로그와 `app.state.event_consumer_error`로 즉시 관측되도록 보완.

---

## 3. 기존 Catalog HTTP 조회 vs `product_snapshot` 우선순위·폴백 정책 현황

- `combination-service` 기존 코드(`app/services/combination_products.py`, `app/services/combination_catalog.py`, `app/services/edit_catalog.py`) 및 문서(`docs/combination-detail.md`, `docs/combination-detail-api.md`)에는 **`product_snapshot`을 Catalog HTTP 조회보다 우선 사용하거나 장애 폴백으로 전환하는 정책이 확정되어 있지 않다.**
  - 현행 문서는 Catalog 장애 시 `503 CURRENT_PRODUCT_UNAVAILABLE` fail-closed를 명시하며(`docs/combination-detail-api.md:234-235`), SKU 옵션별 가격은 상품 단위 `product_snapshot`에 포함되지 않는다.
  - 또한 `catalog-service`의 `EVT-006` 발행(WBS 3.2.1) 및 초기 스냅샷 백필(backfill)이 완료되기 전에 HTTP 조회를 스냅샷 우선으로 전환하면 상품 누락·오래된 가격 노출 위험이 있다.
- 따라서 이번 WBS 3.4.2에서는 **기존 Catalog HTTP 조회 계약을 일절 변경하지 않고** 독립적인 `product_snapshot` 갱신·조회 계층(`product_snapshot_repository.py`)을 구축했으며, 우선순위·폴백 전환은 아래 4절의 팀 협의 후 별도 작업으로 연결한다.

---

## 4. 미확인 실연동 구간 및 협의 필요 사항

1. **`catalog-service` EVT-006 실발행 연동 (WBS 3.2.1 완료 후 재검증 필요)**:
   - 현재 `catalog-service`에서 `catalog-events` / `ProductChanged`를 발행하지 않으므로, WBS 3.2.1 구현 후 실제 Catalog 변경 → Redis Streams → `combination-service` `product_snapshot` 반영 E2E 검증이 필요하다.
2. **기존 Catalog HTTP 조회 vs `product_snapshot` 우선순위·폴백 정책 확정**:
   - `CMB-011` 상세 조회 및 조합 생성/편집에서 `product_snapshot`을 (a) Catalog 장애 시 비-SKU 상품 한정 폴백으로 쓸지, (b) 스냅샷 우선 조회 후 미존재/SKU 항목만 HTTP 조회할지, (c) 초기 전량 백필(API-CAT-I05 또는 배치 적재) 선행 조건을 어떻게 둘지 합의 필요.
3. **`discountPrice=null` 폴백 정책 서비스 간 통일 여부**:
   - `community-service`와 `combination-service`는 `discountPrice=null`일 때 `price_krw = price`로 폴백하는 반면, `order-service`(`ProductSnapshotRepository.java:91`)는 `price_krw = NULL`을 유지한다. Catalog 발행 규격(WBS 3.2.1) 확정 시 `discountPrice` 미할인 표현(정가와 동일값 전송 vs `null` 전송) 기준을 통일하면 혼선을 없앨 수 있다.
4. **운영 배포 전 마이그레이션 선적용**:
   - 운영/스테이징 `combination-service` 배포 전 `combination-service/migrations/apply.psql`(`013_product_snapshot_inbox.sql`)를 `combination` 스키마에 선적용해야 한다.
