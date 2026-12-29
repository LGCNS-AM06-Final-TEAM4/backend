# WBS 3.4.1 대체 상품 구매 이력(ORD-I03) 연동 및 조합 이름 변경·상세 조회 일치 검증 리포트

2026-12-29, `origin/develop` (`43457c73`) 기준 `combination-service`와 `order-service` 코드·계약·테스트를 대조하고, `combination-service` 최소 보완 및 PostgreSQL 18(`postgres:18`) 실검증을 수행했다. 아래 일치 판정은 **일반 BMP 제목 기준 및 코드·모의(로컬 HTTP 루프백 포함) 검증 범위 내**에 한정하며, **WBS R203(3.4.1) 최종 완료 판정은 3절의 잔여 조건(①~④) 완료 전까지 보류**한다.

## 요약

| 항목 | 결과 | 확인 방법 |
| --- | --- | --- |
| `CMB-013` ↔ `API-ORD-I03` 구매 이력 연동 계약 대조 | 코드·모의(로컬 HTTP 루프백 포함) 검증 범위 내 계약 일치 (보완: `.env.example`에 `ORDER_SERVICE_URL` 추가 및 회귀 테스트 11건) | 코드 대조, ASGI + 로컬 TCP HTTP 왕복 테스트 |
| `CMB-012` 이름 변경 ↔ `CMB-011`·`CMB-I01`·`EVT-005`·`order-service` 일치 | 일반 BMP 제목 기준 및 코드·모의(로컬 HTTP 루프백 포함) 검증 범위 내 일치 (회귀 테스트 2건 + PG 실검증 1건 추가; 비BMP 서로게이트 페어 경계는 협의 필요) | 코드 대조, ASGI + PostgreSQL 18.7 실검증 |
| `ruff check` (변경 Python 파일) | 통과 (0건) | `ruff check` |
| `git diff --check` | 통과 (0건) | `git diff --check` |
| PostgreSQL 18 통합·3.4.1 회귀 (`tests/test_generation_postgres.py`, `tests/test_ord_i03_title_sync.py`) | 49 passed (39.59s; PG 36건 + 회귀 13건) | Docker `postgres:18` (PostgreSQL 18.7) |
| 전체 `pytest` 회귀 | 1644 passed, 2 skipped, 138 subtests passed (105.11s) | `pytest -q` (PG 18 연결) |
| 실기동 `order-service` + 실제 DB 주문 이력·Redis Streams 실시간 연동 | **미확인 (건우님 실환경 검증 필요)** | 별도 실환경 통합 점검 항목 |

---

## 1. 대체 상품 구매 이력(`API-ORD-I03`) 연동 대조

### 계약 및 구현 대조 (`combination-service` ↔ `order-service`)

| 항목 | `combination-service` 구현 | `order-service` 구현 | 일치 여부 |
| --- | --- | --- | --- |
| 호출 API | `CMB-013` `GET /api/v1/combinations/{combinationId}/items/{itemId}/alternatives` (`app/api/combination_items.py:34-83`) | `API-ORD-I03` `POST /internal/v1/users/{userId}/purchased-products/check` (`InternalController.java:70-75`) | 일치 |
| URL·헤더·본문 | `POST /internal/v1/users/{quote(owner)}/purchased-products/check`, `X-Internal-Key`, `{"productIds": unique_ids}` (`app/services/edit_catalog.py:492-507`) | `@PathVariable userId`, `@RequestBody PurchasedProductsRequest(List<String> productIds)` (`InternalDto.java:48-50`) | 일치 (`X-Internal-Key` 인바운드 검증은 아래 협의 안건 참고) |
| 요청 상한 | `size` 쿼리 `1..30` (`combination_items.py:43`), 후보 `[:size]` 슬라이스 → 최대 30건 전송 | `MAX_CHECK_IDS = 100`, 초과 시 `400 TOO_MANY_IDS` (`InternalService.java:36, 99-101`) | 일치 (30 ≤ 100) |
| 구매 이력 기준 | 응답 `items[*].productId`·`purchased`(strict `bool`) 검증, `lastPurchasedAt` 허용, `purchasedBefore = p.productId in bought` (`edit_catalog.py:508-525`, `combination_items.py:76`) | `order_line` + `order_group` + `purchase_order` 중 `o.status = 'PAID'`만 집계 (일반·조합 주문 모두 포함, `InternalRepository.java:97-113`) | 일치 |
| 정렬·표시 규칙 | Catalog 정렬(`POPULAR` / `PRICE_ASC`) 순서 유지, `popularBadge = (sort == "POPULAR" and index < 3)`, `priceDiff = p.discountPrice - current.discountPrice` | 요청 순서대로 반환, 탈퇴 사용자는 DB 미조회 후 전부 `purchased=false, lastPurchasedAt=null` (`InternalService.java:102-108`) | 일치 |
| 장애·미설정 처리 | `ORDER_SERVICE_URL` 미설정(후보 > 0)·4xx(401/403/404)·5xx·타임아웃(1회 재시도 후)·부분/중복/비불리언 응답 시 **fail-closed `503 CURRENT_PRODUCT_UNAVAILABLE`** (`edit_catalog.py:185-237, 496-525`). 후보 0건이면 Order 미호출 `200 []`. | 정상 시 `200`, 100건 초과 시 `400 TOO_MANY_IDS` | 현행 유지 (정책 변경 필요 시 협의) |

### 보완 내역

1. **`.env.example` 보완**: `infra/local/stack.yml:262`와 `infra/aws/base/ecs.tf:110`에는 `ORDER_SERVICE_URL`이 설정돼 있으나 `combination-service/.env.example`에 빠져 있어 로컬 단독 기동 시 `CMB-013`이 `503`으로 실패하던 문제를 `ORDER_SERVICE_URL=http://localhost:8086` 추가로 보완했다. 해당 값은 **로컬 단독 실행용(`http://localhost:8086`)**이며, **Docker Compose(`infra/local/stack.yml`) 환경에서는 `http://order-service:8086`**을 사용한다.
2. **회귀 테스트 추가 (`tests/test_ord_i03_title_sync.py`, `tests/test_generation_postgres.py`)**:
   - 로컬 TCP HTTP 루프백 서버(`127.0.0.1`)를 통한 실제 `httpx.AsyncClient` 왕복 검증 (역순 응답 시 `productId` 매핑 및 Catalog 정렬 순서 보존, `X-Internal-Key`, `lastPurchasedAt` 포함 Java 응답 스키마).
   - 전부 구매 이력 없음(탈퇴 사용자 응답 형식 포함) / 전부 구매 이력 있음 / `size=30` 상한 검증.
   - `401 UNAUTHORIZED` / `403 FORBIDDEN` 무재시도 `503` fail-closed 및 엄격 스키마 위반(예상 외 `productId`, 비객체 항목, 정수 `purchased`, `success=false`, 비JSON) `503` 검증.

---

## 2. 조합 이름 변경 ↔ 상세 조회(`CMB-011`) · 스냅샷(`CMB-I01`) · `order-service` 일치 대조

> 주의: **`CMB-016`은 상품 추가(`POST /api/v1/combinations/{combinationId}/items`)**이며, 실제 조합 이름 변경 API는 **`CMB-012` (`PATCH /api/v1/combinations/{combinationId}`)**다 (`app/api/combination_details.py:235-258`).

### 핵심 일치 포인트 검증 결과

1. **즉시 반영 (`CMB-012` → `CMB-011` · `CMB-I01`)**:
   - `edit_combination()` → `save_edit()` (`app/services/combination_editor.py:500-554`)가 `FOR UPDATE` 행 잠금과 조건부 `UPDATE`로 `context.title`, `version (+1)`, `draftSavedAt`을 원자적으로 커밋하고 같은 트랜잭션에 `EVT-005` `DRAFT`(`title` 포함)를 기록한다.
   - 직후 `CMB-011` 상세 조회(`combination_details.py:208-225`)와 `CMB-I01` 내부 스냅샷(`combination_save.py:69-87`, `combination_editor.py:424-497`) 모두 변경된 `title`과 증가된 `version`을 즉시 반환한다.
   - `CombinationUpdate` (`app/schemas/combination_detail.py:145-156`)는 `title` 길이 `1..255`, 앞뒤 공백 불가(`nonblank` — 자동 trim 없이 `400 VALIDATION_ERROR`), `If-Match` 필수(`428 PRECONDITION_REQUIRED` / 버전 불일치 `409 VERSION_CONFLICT`), 소유권 `403 FORBIDDEN` / 미존재 `404 COMBINATION_NOT_FOUND`를 보장한다.
   - `CMB-012`는 `Idempotency-Key` 대신 `If-Match` 낙관적 락을 사용하며, `CMB-018` 저장 API는 `Idempotency-Key` + `If-Match` 멱등성(`200` 재응답 / `422 COMMAND_PAYLOAD_MISMATCH`)을 보장한다.
2. **저장된 조합(`saved=true`)의 이름 변경 전파 (`combination-service` → `order-service`)**:
   - `save_edit()`는 `latest_context.saved`와 `last_save_occurred_at` 컬럼을 보존한 채 `version+1`의 `EVT-005` `DRAFT`(`title` 포함)를 발행한다 (`combination_editor.py:528-553`).
   - `order-service`의 `CombinationSavedHandler.apply()` (`CombinationSavedHandler.java:101-115`)는 `e.hasComposition() && e.version() > currentVersion`이면 `saved.replaceComposition(...)`으로 `saved_combination.title`·구성·`source_version`을 갱신하며, `action="DRAFT"`에서는 `is_saved`·`saved_at`·`saved_state_at`을 건드리지 않는다. (과거 결제 완료 스냅샷 `purchased_combination.title`은 불변 유지)
3. **역방향(`order-service` → `combination-service`) 불일치 여부**:
   - `order-service`의 `MyCombinationController.java`에는 `ORD-021`, `ORD-023`, `ORD-024`, `ORD-025`만 존재하며 **나만의 조합 이름 변경 API(예: `ORD-020`)가 구현돼 있지 않다**.
   - `API-ORD-I05` (`InternalDto.MyCombinationState`, `InternalDto.java:79-89`) 응답에도 `title` 필드가 없다(`savedCombinationId`, `saved`, `status`, `version`, `savedStateAt`만 포함).
   - 따라서 현 시점 코드·모의(로컬 HTTP 루프백 포함) 검증 범위와 일반 BMP 제목 기준에서 조합 이름 변경의 단일 원천은 `combination-service` `CMB-012`이며, 역방향 불일치는 발생하지 않는다. (단, 비BMP 서로게이트 페어 포함 제목의 255자 경계 차이는 4절 1번 협의 항목 참고)

---

## 3. WBS R203(3.4.1) 최종 완료 보류 조건 및 미확인 실환경 구간 (건우님 실환경 검증 필요)

**WBS R203(3.4.1) 최종 완료 판정은 아래 4개 조건이 모두 완료되기 전까지 보류한다.**

1. **제목 길이 계약 정리(UTF-16 vs 코드 포인트)**: `CMB-012`(Python Unicode 코드 포인트 `<= 255`)와 `order-service` `EVT-005`(Java UTF-16 code unit `<= 255`) 간 비BMP 서로게이트 페어 경계 정책 합의 및 반영 여부 확정
2. **실제 Order DB 주문 이력 기반 `CMB-013 → ORD-I03` 실호출**: 실제 기동된 `order-service` + PostgreSQL `orders` 스키마의 `PAID` / 비결제(`PENDING`·`FAILED`) 주문 이력 대상 실시간 연동 검증
3. **실제 Redis Streams `EVT-005` 소비 후 조회 비교**: 실제 기동된 `combination-service` → Redis Streams(`combination-events` / `CombinationSaveRequested`) → `order-service`(`CombinationSavedConsumer`) 소비 완료 후 `ORD-023` 목록 / `ORD-025` 상세와 `CMB-011` 재조회 `title` 일치 비교
4. **Gateway 경유 보안 검증**: Gateway 경유 `X-User-Id` 주입·외부 헤더 제거 및 `/internal/**` 외부 차단 확인

---

## 4. 협의 안건 (임의 변경하지 않음)

1. **`CMB-012` ↔ `EVT-005` 제목 길이 계약 차이 (Unicode 코드 포인트 vs UTF-16 code unit)**: `CMB-012`는 Python Unicode 코드 포인트 기준 `len(title) <= 255`(`app/schemas/combination_detail.py:146`)를 허용하지만, `order-service`의 `CombinationSavedEvent.java:31,55` 및 `CombinationSavedHandler.java:58`은 Java UTF-16 code unit 기준 `String.length() <= 255`로 검증한다. 이로 인해 서로게이트 페어(이모지 등, 예: 이모지 128개 = Python 128자 / Java UTF-16 256)가 포함된 제목은 `CMB-012`에서 수락되지만 `EVT-005` 소비 시 `InvalidEventException`으로 거절되는 경계가 존재하므로 양 서비스 간 길이 기준 통일(예: `combination-service` UTF-16 길이 검증 추가 또는 `order-service` codePointCount 검증 전환)을 협의해야 한다.
2. **`order-service` `/internal/v1/**` 인바운드 `X-Internal-Key` 검증 부재**: `combination-service`는 `ORD-I03`·`ORD-I05` 호출 시 `X-Internal-Key`를 전송하지만, `order-service` `InternalController`·`WebMvcConfig`에는 `ServiceRequestAuth.requireInternal` 인바운드 검증이 연결돼 있지 않다(다른 서비스와 대칭성 확보를 위해 주문 도메인 별도 이슈로 검토 필요).
3. **`ORD-I03` 장애 시 정책 (`fail-closed 503` vs `fail-open purchasedBefore=false`)**: 현재 `combination-service`는 Order 장애·미설정 시 가짜 `false`를 만들지 않고 `503 CURRENT_PRODUCT_UNAVAILABLE`을 반환한다(기존 계약 유지). Order 장애 중에도 대체 상품 선택을 허용해야 한다면 팀 합의 후 변경한다.
4. **저장된 조합(`saved=true`) 편집 동기화 및 향후 `order-service` 이름 변경 API 추가 시 계약**: `CombinationSavedHandler.java:46`에 `[가정: 저장본 동기화 미정]` 주석이 남아 있으며, 향후 `order-service`에 별도 이름 변경 API(`ORD-020` 등)를 추가할 경우 조합 상세(`CMB-011`)와 분리 정책으로 갈지 `ORD-I05`/역방향 이벤트로 동기화할지 사전 합의가 필요하다.
5. **`CMB-012` `title` 앞뒤 공백 정책**: 현재 `nonblank()`는 앞뒤 공백을 자동 trim하지 않고 `400 VALIDATION_ERROR`로 거절한다. FE에서 입력값을 trim해 보내는 현 계약을 유지할지 서버 trim을 허용할지 확인이 필요하면 협의한다.
