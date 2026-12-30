# 조합 상세·편집·저장·내부 스냅샷 API (2.5.8 / 2.5.10)

간식·음료 선정과 최초 한 번의 LLM 추천 이유 생성은
[combination-llm-recommendations.md](combination-llm-recommendations.md)를 따른다.
새 생성 경로는 최소 단계 0으로 시작하며 FE 응답에 전체 sideRecommendations를 포함한다.
아래의 store_completed_combination은 기존 완료 결과를 저장하는 하위 함수다.
새 생성 worker는 generate_completed_combination을 호출해야 후보 선정·LLM 이유 생성까지 이어진다.

최신 develop의 #144 상세 조립기를 CMB-011과 CMB-012에 연결한다.
사용자 ID는 Gateway가 주입한 `X-User-Id`를 사용하며 업무 서비스 포트는 비공개망에 둔다.
서버 시작 시 샘플 조합을 만들지 않는다. 없는 조합은 404, 다른 사용자 조합은 403이다.

## API

- CMB-011: `GET /api/v1/combinations/{combinationId}`
- CMB-012: `PATCH /api/v1/combinations/{combinationId}`
- CMB-018: `PUT /api/v1/combinations/{combinationId}/saved`
- CMB-I01: `GET /internal/v1/combinations/{combinationId}/snapshot`
- CMB-010 worker 호출 경계: `POST /internal/v1/combinations`
- 성공 응답은 `{"success": true, "data": <CombinationDetail>, "error": null}`이다.
- 모든 오류 응답의 `message`는 사용자에게 보여 줄 한국어 문구다. `code`는 식별자이며
  코드 문자열을 그대로 사용자 문구로 노출하지 않는다.
- 변경 요청은 본문에 `title` 또는 `sliderLevel`을 포함하고, `If-Match` 헤더에 현재 조합
  version을 보내야 한다. 두 항목을 함께 바꿀 수도 있다.
- 본문에 `version`을 넣는 구버전 형식은 `VALIDATION_ERROR`다.
- `If-Match`가 없거나 정수가 아니면 428 `PRECONDITION_REQUIRED`다.
- 제목은 앞뒤 공백 없이 1~255자, 단계는 사전 계산된 0 이상의 정수다.
  null, 빈 변경, 문자열 단계, 임의 상품·수량 변경 필드는 400 `VALIDATION_ERROR`다.
- 범위 밖 단계는 400 `INVALID_SLIDER_LEVEL`, 오래된 version은 409
  `VERSION_CONFLICT`다. 충돌 시 상세를 다시 조회한 뒤 수정한다.
- 변경 성공 시 version이 1 증가하고 draftSavedAt이 ISO-8601 UTC 초 단위(`...Z`)로 갱신된다.
  응답에는 CMB-012 명세의 조합명·단계·금액·includedItemIds·version·draftSavedAt가 담긴다.
  독립 DB 세션의 CMB-011 재조회에서도 같은 값이 반환된다.
  성공한 초기 생성과 편집은 `outbox_event`에 EVT-005 `DRAFT`를 같은 DB 트랜잭션으로 기록하고,
  발행기가 `combination-events / CombinationSaveRequested`로 전달한다.

```http
PATCH /api/v1/combinations/combination-sample-001
X-User-Id: user-1
If-Match: 1
Content-Type: application/json

{"sliderLevel": 0, "title": "새 이름"}
```

가상 테스트의 주요 응답 값:

```json
{
  "combinationId": "combination-sample-001",
  "title": "새 이름",
  "version": 2,
  "sliderLevel": 0,
  "totalAmount": 7500,
  "soldOutCount": 0
}
```

위 예시는 data 중 주요 필드만 발췌했다. 전체 필드는 OpenAPI의 `DetailEnvelope`와
기존 `CombinationDetail`을 따른다. `saved`는 상세 조회 시 Order ORD-I05 상태(`saved`,
`status`, `savedStateAt`)와 로컬 마지막 저장 요청 시각(`combination_detail.last_save_occurred_at`)을
비교해 판정한다. 저장 요청 후 반영 대기 구간(`ORDER_SAVE_PENDING_SECONDS`, 기본 30초) 내의
미반영 지연은 `true`로 보정하고, 실제 삭제 확정 또는 대기 시간 초과 시에는 Order 응답을 우선하며,
일시적 장애 시에만 조합 로컬 `context.saved`로 폴백한다. 조합 편집·생성으로 확정된 구성은
EVT-005(`action=DRAFT`)를, CMB-018 저장 요청은 EVT-005(`action=SAVE`)를 outbox에 기록한다.

## 조합 저장 API (CMB-018)

| 항목 | 계약 |
| --- | --- |
| API | 나만의 조합 저장 요청 (저장 전용) |
| Method/URI | `PUT /api/v1/combinations/{combinationId}/saved` |
| 필수 헤더 | `X-User-Id`(Gateway 주입 사용자 ID), `Idempotency-Key`(UUID), `If-Match`(현재 조합 version 양의 정수) |
| 요청 본문 | `{"saved": true}` (`saved=true`만 허용) |
| 성공 응답 | `200` `{"success": true, "data": {"combinationId", "saved", "version", "eventId"}, "error": null}` |
| 멱등성 | 동일 `(owner, Idempotency-Key)` + 동일 `(combinationId, version, saved)` 재요청은 기존 `200` 응답(동일 `eventId`) 재반환 |
| 저장 전용 정책 | 최초 요청에서 `saved=false`는 `400 VALIDATION_ERROR`(명령·outbox 미기록). 이미 `saved=true`로 처리된 키를 `saved=false`·다른 `If-Match`·다른 `combinationId`로 재사용하면 `422 COMMAND_PAYLOAD_MISMATCH` |
| 트랜잭션 | `combination_detail.context.saved=true`, `combination_detail.last_save_occurred_at` 갱신(UTC 초 단위 현재 시각; 최대 5초 이내 소폭 시계 역행 시 이전 저장 시각 유지로 단조 보정, 5초 초과 미래값은 재사용 차단), `combination_save_command` 기록, `outbox_event` EVT-005(`action="SAVE"`, 동일 `occurredAt`) 추가를 단일 `FOR UPDATE` DB 트랜잭션으로 커밋 |
| 오류 코드 | `400 VALIDATION_ERROR`, `401 UNAUTHORIZED`, `403 FORBIDDEN`, `404 COMBINATION_NOT_FOUND`, `409 VERSION_CONFLICT`, `422 COMMAND_PAYLOAD_MISMATCH`, `428 PRECONDITION_REQUIRED` |

```http
PUT /api/v1/combinations/combination-sample-001/saved
X-User-Id: user-1
Idempotency-Key: 550e8400-e29b-41d4-a716-446655440000
If-Match: 1
Content-Type: application/json

{"saved": true}
```

```json
{
  "success": true,
  "data": {
    "combinationId": "combination-sample-001",
    "saved": true,
    "version": 1,
    "eventId": "0193f2a4-5b6c-7d8e-9f01-23456789abcd"
  },
  "error": null
}
```

- 저장 취소(나만의 조합 삭제)는 Order 도메인(`ORD-021`/`ORD-024`)에서 수행한다. CMB-018은 저장(`saved=true`) 전용이다.
- CMB-018은 조합 `version`을 증가시키지 않으며, `If-Match`가 DB의 최신 `version`과 다르면 `409 VERSION_CONFLICT`를 반환한다.

## 내부 스냅샷 API (CMB-I01)

| 항목 | 계약 |
| --- | --- |
| API | Order 장바구니 담기·구매 연동용 현재 조합 스냅샷 조회 |
| Method/URI | `GET /internal/v1/combinations/{combinationId}/snapshot?userId={userId}` |
| 인증/파라미터 | Gateway 외부 차단, `X-Internal-Key` 헤더 필수, `userId` 쿼리 필수(`[A-Za-z0-9_-]{1,128}`) |
| 성공 응답 | `200` `{"success": true, "data": <CombinationSnapshot>, "error": null}` |
| 응답 필드 | `combinationId`, `title`, `imageUrl`, `version`, `situationKey`, `mode`, `servings`, `items`(`productId`, `skuId`, `quantity`, `role`), `allergyWarningCount`, `cannotEatWarningCount` |
| 포함 기준 | 현재 `excluded=false`인 항목만 `items`와 경고 집계(`allergyWarningCount`, `cannotEatWarningCount`)에 포함. 포함 항목이 없거나 상품·수량 스냅샷이 손상된 경우 `400 VALIDATION_ERROR` |
| 오류 코드 | `400 VALIDATION_ERROR`, `401 UNAUTHORIZED`, `403 FORBIDDEN`, `404 COMBINATION_NOT_FOUND` |

```http
GET /internal/v1/combinations/combination-sample-001/snapshot?userId=user-1
X-Internal-Key: <internal-key>
```

```json
{
  "success": true,
  "data": {
    "combinationId": "combination-sample-001",
    "title": "가상 레시피 조합",
    "imageUrl": null,
    "version": 1,
    "situationKey": "GENERAL",
    "mode": "COOK",
    "servings": 1,
    "items": [
      {"productId": "0001002", "skuId": null, "quantity": 3, "role": "MAIN"},
      {"productId": "0002001", "skuId": null, "quantity": 1, "role": "MAIN"}
    ],
    "allergyWarningCount": 0,
    "cannotEatWarningCount": 0
  },
  "error": null
}
```

## 내부 생성 API

| 항목 | 계약 |
| --- | --- |
| API | 조합 생성 worker의 내부 호출 경계 |
| Method/URI | `POST /internal/v1/combinations` |
| 인증 | Gateway 밖에서 차단되고 `X-Internal-Key` 헤더가 필수 |
| 접근 | 공개 FE가 직접 호출하지 않는 내부 API |
| 요청 | `CombinationGenerationInput` 전체 |
| 성공 | `200 DetailEnvelope`, 생성된 전체 슬라이더 상세 응답 |
| 멱등성 | 같은 `combinationId`와 같은 생성 payload는 기존 결과를 재사용하고 `200`을 반환 |
| 충돌 | 같은 ID에 다른 payload는 `409 COMBINATION_GENERATION_CONFLICT` |

요청 본문은 다음 최상위 필드로 구성한다.

```json
{
  "owner": "member-id",
  "calculation": {},
  "context": {},
  "mainProducts": [],
  "sideCandidates": [],
  "profile": {}
}
```

- `owner`: Gateway에서 확인된 사용자 식별자
- `calculation`: 기존 계산기의 `SUCCEEDED` 완료 결과
- `context`: 메인 고정 조합과 초기에 선택된 슬라이더 상태
- `mainProducts`: 계산된 메인 상품의 현재 스냅샷
- `sideCandidates`: 간식·음료 후보
- `profile`: 상황·레시피명·선호·제외·알레르기·간식·음료 개수

이 경계는 공개 CMB-010과 작업 상태 큐를 대체하지 않는다. CMB-010 worker가 카드 선택과
확정 조건을 계산기에 전달한 뒤 이 API를 호출해야 한다.

오류 응답 예시는 다음과 같다.

```json
{
  "success": false,
  "data": null,
  "error": {
    "code": "VERSION_CONFLICT",
    "message": "다른 기기에서 조합이 변경되었습니다. 최신 내용을 불러왔어요."
  }
}
```

## 오류 계약

| HTTP | code | 사용자 표시 message |
| --- | --- | --- |
| 400 | VALIDATION_ERROR | 입력값을 확인해 주세요. |
| 400 | INVALID_SLIDER_LEVEL | 슬라이더 범위를 벗어난 단계입니다. |
| 401 | UNAUTHORIZED | 로그인이 필요합니다. |
| 403 | FORBIDDEN | 다른 사용자의 조합에는 접근할 수 없습니다. |
| 404 | COMBINATION_NOT_FOUND | 조합을 찾을 수 없습니다. |
| 428 | PRECONDITION_REQUIRED | 현재 조합 버전을 확인한 뒤 다시 시도해 주세요. |
| 409 | VERSION_CONFLICT | 다른 기기에서 조합이 변경되었습니다. 최신 내용을 불러왔어요. |
| 409 | COMBINATION_GENERATION_CONFLICT | 같은 생성 요청이 다른 내용으로 이미 접수되었습니다. |
| 422 | COMMAND_PAYLOAD_MISMATCH | 멱등성 요청 내용이 기존 요청과 다릅니다. |
| 502 | RECOMMENDATION_GENERATION_FAILED | 추천 이유를 생성하지 못했어요. 다시 시도해 주세요. |
| 503 | CURRENT_PRODUCT_UNAVAILABLE | 현재 상품 정보를 확인하지 못했어요. 잠시 후 다시 시도해 주세요. |
| 503 | SERVICE_UNAVAILABLE | 서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요. |

## 단계 구성과 현재가

생성 작업이 전달한 모든 MAIN 상품은 모든 단계에 포함한다. 단계 0은 메인만 포함하며,
이후 단계마다 전달받은 추천 순서의 SIDE 상품 한 줄씩을 누적한다. 이 순서는 저장 후
고정되고 상품·SKU·포장 수량은 바꾸지 않는다. 임의 재추천이나 AI 호출은 없다.
각 단계에는 기본 추천 문구, 포함 itemId 목록과 금액을 저장한다.
초기 제외 상태는 이 단계 중 하나와 일치해야 하며 메인 제외는 허용하지 않는다.

조회/변경마다 기존 Catalog 상품 상세 API `GET /api/v1/products/{productId}`에서 현재가를
조회한다. `CATALOG_SERVICE_URL` 기본값은 `http://catalog-service:8082`이며 별도 실행 시
접근 가능한 주소로 지정한다. 요청에는 확인된 사용자 ID를 전달하며 타임아웃은 5초다.
SKU는 응답 options의 정확히 일치하는 skuId와 해당 price·saleStatus를 사용한다.
상품 기본 판매가로 SKU 가격을 대체하지 않는다.

한 요청에서 받은 같은 상품 스냅샷으로 모든 단계와 선택 단계 합계를 계산하므로,
선택 단계의 totalAmount와 sliderLevels의 금액이 일치한다. 판매가가 같으면 변경 후
재조회 금액도 같다. 이후 판매가나 품절 상태가 바뀌면 현재가로 다시 계산한다.
품절은 표시를 유지하되 합계에서 제외한다. 상품 ID 앞자리 0은 보존한다.

Catalog의 일괄 조회에서 찾지 못한 상품은 삭제·미공개로 간주해 품절로 표시한다.
생성 시 저장한 상품명·이미지·가격 스냅샷이 있으면 이름과 이미지를 유지하고, 현재가를
알 수 없는 경우 표시용 판매가를 0원으로 사용하며 합계와 단계 금액에는 제외한다.
Catalog 장애·누락·잘못된 일괄 응답은 503 `CURRENT_PRODUCT_UNAVAILABLE`이며 생성 시점
가격으로 대체하지 않는다. SKU가 필요한 항목은 일괄 조회 후 상품 상세를 한 번 더 조회해
정확한 SKU 판매가와 판매 상태를 확인한다. 가격/판매 상태 미확인이나 미완료 계산 등 조립 오류는
409와 기존 상세 조립 오류 코드를 반환한다. 실패한 변경은 저장하지 않는다.
알레르기 경고는 생성 흐름이 제공한 판정을 보존한다. allergyChecked=false이면
`ALLERGY_NOT_VERIFIED`를 내부 로그에 남기며 안전 판정이나 가짜 ALLERGY 경고를 만들지 않는다.
상품/사용자 알레르기의 실시간 재검증 및 미검증 UI 정책은 별도 작업이다.

## 생성 결과 연결과 DB 배포

생성 worker의 결과·outbox 저장 트랜잭션은 다음 함수를 호출한다.

```python
store_completed_combination(db, owner, calculation, context, current_products)
```

- context.combinationId에는 반드시 CMB-006의 resultId를 그대로 넣는다.
- calculation은 기존 계산기의 SUCCEEDED 결과로, 슬라이더에 사용할 메인·사이드 전체를 포함한다.
- context.items는 고정 itemId·productId·skuId·MAIN/SIDE·초기 제외 여부를 제공한다.
  SIDE의 순서는 생성 작업에서 이미 정해진 추천 순서다.
- context의 title·imageUrl·saved·version·draftSavedAt·pantryLabels는 생성 작업 책임이다.
  함수는 초기 sliderLevels를 생성하므로 입력의 기존 단계 스냅샷은 사용하지 않는다.
- current_products는 단계 금액과 기존 경고 판정을 저장하는 입력이다. 상세 재조회 가격은
  이 입력을 재사용하지 않고 Catalog에서 읽는다.
- 함수는 flush만 수행한다. 호출자가 결과·outbox와 함께 commit/rollback한다.
  같은 combinationId에 같은 payload를 재시도하면 기존 결과를 재사용하고, 다른 payload는
  `COMBINATION_GENERATION_CONFLICT`로 거절한다.

배포 전 combination 스키마에 서비스 마이그레이션
`migrations/004_combination_detail.sql`,
`migrations/005_combination_generation_command.sql`,
`migrations/006_combination_outbox.sql`,
`migrations/009_combination_save_command.sql`,
`migrations/010_combination_last_save_occurred_at.sql`을 적용한다.
Python 서비스는 기동 시 마이그레이션을 자동 실행하지 않는다.
`apply.psql`은 테이블 존재 여부를 확인해 shopping과 조합 상세 SQL을 각각 필요한 경우에만 실행한다.
파일 번호만으로 전체 SQL을 매 기동마다 재실행하는 미사용 헬퍼는 제거했다.
운영 배포와 기동 전 apply.sql 위치는 `migrations/apply.psql`이며, 이를 실행하는 담당자와
롤백 기준은 배포 담당자가 별도 명시한다. 애플리케이션의 create_all로 운영 DB를 변경하지 않는다.
마이그레이션 적용과 #129 worker 연결 전에는 실제 생성 조합을 이 API에서 조회할 수 없다.
다른 서비스 스키마는 읽거나 쓰지 않는다.

## AWS 연결 및 저장 상태 일관성

Terraform은 combination 태스크에 기존 내부 공유 키를 Secrets Manager 참조로 주입하고,
Catalog·Order의 Cloud Map 주소를 CATALOG_SERVICE_URL·ORDER_SERVICE_URL에 연결한다.
Order의 Cloud Map 등록도 필요하다. 실제 반영은 인프라 담당자의 Terraform 적용과 다음 배포에서
이뤄진다. 키 값을 환경변수 평문이나 코드에 넣지 않는다.

CMB-011 상세 조회의 `order_saved_status()`는 Order 내부 API `ORD-I05`
(`GET /internal/v1/users/{owner}/my-combinations/by-combination/{combinationId}`) 응답
(`saved`, `status: "DRAFT" | "SAVED" | "DELETED"`, `savedStateAt`)과
`combination_detail.last_save_occurred_at`(공개 `CombinationDetail` 응답에는 미노출)을 비교해
저장 여부를 판정한다.

- **저장 시각 단조 보정 상한**: `CMB-018` 저장 시 서버 간 최대 5초 이내(`MAX_SAVE_CLOCK_SKEW_SECONDS=5`) 소폭 시계 역행이 발생하면 이전 `last_save_occurred_at`을 유지해 Order가 재저장 이벤트를 과거로 무시하지 않도록 보호하며, 5초를 초과하는 비정상 미래값은 재사용하지 않고 현재 UTC 시각(`now_sec`)으로 기록한다.
- **반영 대기 구간 (`is_pending`)**: `last_save_occurred_at`이 존재하고 `ORDER_SAVE_PENDING_SECONDS`(기본 `30`, `>= 0`)가 `0`보다 크며, **Order 응답을 수신해 판정하는 시점의 `now_utc`** 기준으로 `0 <= now_utc - last_save_occurred_at <= ORDER_SAVE_PENDING_SECONDS`인 경우에만 비동기 반영 대기 구간으로 인정한다. (미래 시각에 의한 음수 경과는 차단하며, `ORDER_SAVE_PENDING_SECONDS=0`이면 지연 유예를 즉시 비활성화한다.)
- **`200` + `data.saved == true`**: Order 저장 확정으로 즉시 `saved: true`를 반환한다.
- **`200` + `data.saved == false`**:
  - `savedStateAt` 키가 응답에 없는 경우(구버전 Order 응답): 롤링 배포 안전 방어로 즉시 `saved: false`를 반환한다.
  - `savedStateAt == null`(`DRAFT`, 저장 여부 변경 이력 없음): `is_pending`이면 `saved: true`, 제한 시간 초과이거나 `last_save_occurred_at`이 없으면 `saved: false`를 반환한다.
  - `savedStateAt`이 유효한 ISO-8601 타임스탬프인 경우(`status="DELETED"` 등, 타임존 오프셋 포함 UTC 변환):
    - `is_pending`이고 `last_save_occurred_at > savedStateAt`(엄격 부등호 `>`)이면 삭제 이후 재저장 미반영 지연 구간으로 `saved: true`를 반환한다.
    - `last_save_occurred_at <= savedStateAt`(동일 초 포함 실제 삭제 확정)이거나 대기 시간 초과·`last_save_occurred_at` 부재 시 즉시 `saved: false`를 반환한다.
  - `savedStateAt`이 문자열/`null`이 아니거나 ISO-8601 파싱 불가(타임존 누락·UTC 변환 `OverflowError` 포함)인 경우: 경고 로그를 남기고 로컬 `context.saved`로 폴백한다.
- **`404` + `error.code == "MY_COMBINATION_NOT_FOUND"`** (재시도 없음):
  - PR #292 이후 삭제된 조합은 `200 status="DELETED"`를 반환하므로, `is_pending` 구간 내 `404`는 DRAFT/SAVE 미도착 지연 구간으로 보아 `saved: true`를 반환한다.
  - 대기 시간 초과이거나 `last_save_occurred_at`이 없는 경우(미저장 조합, V5 이전 삭제 조합, 발행 지연/유실 만료)는 `saved: false`를 반환해 무기한 저장 상태 오표시를 차단한다.
- **기타 `4xx`(`404 ENDPOINT_NOT_FOUND` 등) / `5xx`·타임아웃(1회 재시도 후) / 네트워크·JSON 오류**:
  로컬 `context.saved`로 폴백한다.

### 롤링 배포 호환성, 배포 순서, 운영 한계 및 주문팀 잔여 협의 사항

- **저장 위치 및 롤링 배포 호환성**: `DetailContext`는 `extra="forbid"` 엄격 검증을 사용하므로 `row.context` JSON에 새 키를 추가하지 않고 `combination.combination_detail.last_save_occurred_at TIMESTAMPTZ NULL` 별도 컬럼(`migrations/010_combination_last_save_occurred_at.sql`)에 저장한다. 구버전 리더는 ORM에 선언된 컬럼만 `SELECT`하고 `row.context`에 미정의 키가 없으므로 롤링 배포 중에도 안전하며, `save_edit`(`PATCH` 및 `CMB-014/016/017`)가 `row.context`를 갱신할 때도 별도 DB 컬럼이 자동으로 보존된다.
- **배포 순서 (필수)**:
  1. `order-service` **전 인스턴스**에 PR #292 + Flyway `V5__saved_combination_saved_state_at.sql` 선배포 완료 (`ORD-I05`의 `200 status="DELETED"` 및 `savedStateAt` 제공 확보)
  2. `combination-service` 마이그레이션 `migrations/010_combination_last_save_occurred_at.sql` 선적용 필수
  3. `#258` `combination-service` 배포
- **운영·배포 한계**:
  1. **Order 일시 장애 폴백**: Order `5xx`·타임아웃(1회 재시도 후) 등 일시 장애 시에는 `ORDER_SAVE_PENDING_SECONDS` 만료 여부와 무관하게 기존 로컬 `context.saved` 폴백을 유지한다.
  2. **구버전 Order 혼재 시 404 오인 가능성**: 구버전 Order는 삭제 조합에도 `404 MY_COMBINATION_NOT_FOUND`를 반환하므로, Order 전 인스턴스 선배포 전에 `combination-service`를 배포하면 삭제 직후 `ORDER_SAVE_PENDING_SECONDS` 구간 동안 미반영으로 오인(`saved: true`)될 수 있다. 따라서 **Order 전 인스턴스(PR #292 + V5) 선배포 완료 후 `combination-service` 배포가 필수**다.
  3. **DB 마이그레이션 선적용 필수**: `migrations/010_combination_last_save_occurred_at.sql`이 적용되지 않은 상태에서 신버전 `combination-service`를 기동하면 `last_save_occurred_at` 컬럼 조회/갱신이 실패하므로 반드시 배포 전 선적용해야 한다.
  4. **롤링 배포 중 구버전 writer 한계**: 롤링 배포 과도기에 구버전 `combination-service` 인스턴스가 처리한 `CMB-018` 저장은 `last_save_occurred_at`을 기록하지 않아(`NULL`) 해당 저장 건에 한해 반영 지연 유예(`is_pending`)가 적용되지 않는다.
- **주문 서비스 측 별도 협의 잔여 사항**:
  - **동일 1초(`==`) 경계 정책 차이**: 초 단위 타임스탬프에서 삭제와 재저장이 같은 초에 발생한 경우, **조합 상세 조회(`order_saved_status`)는 `last_save_occurred_at <= savedStateAt`이면 `False`(삭제 우선)**로 판정하는 반면, **주문 서비스(`CombinationSavedHandler`)는 미처리된 동일 초 `SAVE`를 `!at.isBefore(lastState)` 조건으로 수용**한다. 따라서 반영 지연 구간에는 일시적으로 `False`가 노출되다가 주문 서비스 소비 완료(`200 saved: true`) 후 `True`로 수렴할 수 있으며, 양측 동일 초 정책 통일 또는 서브초 정밀도가 필요한 경우 주문팀과 별도 협의한다.
  - **`MyCombinationService` 삭제 재시도 가드**: 주문 서비스의 삭제(`ORD-021`/`ORD-024`) 처리 시 동시 EVT-005 재시도·중복 소비 경합에 대한 추가 가드 정책은 주문 도메인 범위에서 별도 협의·보완한다.

## 검증

Python 3.11에서 다음 명령을 실행한다.

```powershell
.venv/Scripts/python.exe -m pytest -v
node --test tests/test_publish_output.mjs
```

통합 테스트는 가상 상품만 쓰며 임시 파일 SQLite DB와 요청별 독립 세션으로
상세 → 단계/이름 변경 → 재조회를 검증한다. 동시 수정 충돌, commit 실패 롤백,
잘못된 입력, 가격 미확인, 품절, 다른 사용자 접근, AI 호출 금지도 검증한다.
Catalog 어댑터는 httpx MockTransport로 실제 Java 응답 필드와 SKU 계약을 검증한다.
실제 PostgreSQL·Gateway·Catalog·Order·#129 생성 worker를 묶은 검증은 별도로 필요하다.

2026-12-24 검증 결과: Python 3.11.1 전체 pytest 247개와 subtest 138건 통과,
비공개 `CATALOG_RELEASE_ZIP` 미제공으로 1개 건너뜀. 신규 계산·저장·HTTP·Catalog 검증
31개 통과, Node 출력 복구 테스트 7개 통과, 변경 Python 파일 Ruff 검사 통과.
실제 PostgreSQL 마이그레이션과 서비스 간 네트워크 통합 검증은 실행하지 않았다.

PR #202 CI 수정 검증(2026-12-24): Python 3.11.18 전체 pytest 410개와 subtest 138건 통과.
비공개 Catalog ZIP과 COMBINATION_TEST_POSTGRES_URL 미제공으로 각각 1개 건너뜀.
Gateway 신뢰 설정을 넣은 정상 생성·편집 및 신뢰하지 않는 헤더의 401 거절을 함께 확인했다.
DB 연결 1개로 동시 GET/PATCH 8건을 검증했으며, 외부 API 대기 중 요청의 DB 트랜잭션이
종료되고 동시 수정은 1건 성공·7건 VERSION_CONFLICT로 처리됐다. 상품명 공백 정리와
잘못된 표시 정보의 503 처리도 확인했다. Node 테스트 7개, 변경 Python 파일 Ruff 검사 통과.
Docker 빌드의 테스트 제외는 제거했지만 로컬 Docker 실행 환경이 없어 이미지 빌드는 미실행이다.
실제 GitHub CI 결과는 PR 브랜치에 수정 사항을 push한 뒤 확인해야 한다.

## 상품 추가 검색(CMB-015)의 다른 표기

Catalog 검색은 상품명과 브랜드의 글자만 비교한다. 그래서 `모차렐라`로는 `모짜렐라` 상품이, `리코타치즈`로는 `리코타 치즈`
상품이 나오지 않는다. combination-service가 같은 음식의 다른 표기로도 차례로 물어본다. 목록은 `app/services/search_words.py`에 있다.

- 단어 묶음: 판매 상품명에서 실제로 갈리는 철자와 같은 뜻의 말을 모았다. 검색어의 앞이나 뒤에 붙은 말도 바꾼다(`딸기쨈` → `딸기잼`).
- 입력만 알아듣는 말: 우리 상품명에 없거나 다른 상품까지 찾는 말이다. `포도주`는 `포도주스`에도 들어 있어 `와인`으로만 바꿔 찾는다.
- 띄어쓰기: 띄어 쓴 검색어는 붙여서도 찾고, 붙여 쓴 검색어는 `치즈`·`소스`처럼 자주 쓰는 끝말 앞을 띄어서도 찾는다.
- 입력한 말로 찾은 상품이 먼저 나온다. 다른 표기는 결과가 한 페이지를 채우지 못할 때만 찾고, 입력한 말까지 최대 6개다.
- 여러 표기에 걸린 상품은 한 번만 나온다.
- `스파게티`와 `파스타`, `명태`와 `코다리`처럼 뜻이 다른 말은 묶지 않는다. `요구르트`는 주로 마시는 상품, `요거트`는 떠먹는
  상품이라 `그릭`과 `마시는`·`드링킹`이 붙은 말만 서로 찾는다. 음식을 더할 때는 다른 상품명에 들어 있는 글자인지 먼저 확인한다.
- 다른 표기가 다른 음식 이름 안에만 있으면 뺀다. `캔디`를 찾을 때 `사탕수수 원당`은 나오지 않는다. 입력한 말로 찾은 상품은 빼지 않는다.
- Catalog가 받지 않는 255자가 넘는 표기는 찾지 않는다.
- 레시피 재료 사전(`ingredient_synonyms.json`)은 쓰지 않는다. 거기서는 `흰밥`이 `밥`이라 `김밥`까지 나온다.
- 앱의 일반 상품 검색은 Catalog가 직접 처리하므로 바뀌지 않는다.
