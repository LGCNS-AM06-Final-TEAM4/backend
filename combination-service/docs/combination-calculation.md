# 2.5.7 레시피 재료–상품 매핑 및 CMB-010 계산

## 범위

작업 실행 측에서 호출할 비동기 계산 함수다. 대표 카드가 선택한 레시피 한 개와 고정 상품 후보로
재현 가능한 구매 구성을 만든다. 공개 POST /api/v1/combinations의 202 접수·작업 큐·취소·DB 저장·
EVT-005 발행은 계산기에서 하지 않는다. 계산기는 LLM을 호출하지 않고, 상품 후보는 넘겨받은 공급자로만 조회한다.
실제 레시피와 Catalog 상품 연결은 [generation-data.md](generation-data.md)에 있다.

기존 ranking.CandidateItem의 product_id:int 모델은 사용하지 않는다.
새 CombinationCandidate는 문자열 product_id를 검증하고 '0001002' 같은 원형을 그대로 유지한다.
원천 recommendable을 계산에서 다시 승인하거나 덮어쓰지 않는다. 상품 공급자의 조회 결과와
명시적 판매 상태·가격·검증된 포장 메타데이터를 소비한다.

## 입력 경계

- calculate_combination(CalculationInput, CandidateProvider)가 worker 연결 지점이다.
- parse_calculation_input은 내부 작업 입력의 ID·인원·수량·필드 타입을 검증한다.
- CandidateProvider.candidates(semantic_id, ingredient_name)는 HTTP 라이브러리에 의존하지 않는다.
- SampleCandidateProvider는 작성한 가상 계약 샘플만 사용한다. 샘플 키가 없으면 미준비이며 빈 결과로 처리하지 않는다.
- `CatalogCandidateProvider`는 비공개 데이터 파일에서 재료의 상품 ID를 찾아 POST /internal/v1/products/batch로 조회한다.
  상품의 semantic ID는 파일의 연결을 쓴다. 요청한 상품 ID가 items와 notFoundIds에 정확히 한 번씩 있어야 한다.
- 모든 ID가 notFoundIds에 있으면 확인된 후보 0건이다. 파일에 없는 재료는 CATALOG_DATA_NOT_READY다.
  다른 비정상 상태는 CATALOG_UNAVAILABLE, 깨진 성공 응답은 CATALOG_RESPONSE_INVALID다.

입력 전체 예시는 tests/fixtures/combination/sample.json의 calculationInput에 있다.
requestId·eventCardId·recipe·기준 인분·요청 인원·카탈로그 버전·보유 조미료 ID·포장 메타데이터를 받는다.
headcount는 1~20 정수다. 수량은 양수 정수·Decimal·소수 문자열 또는 미확인 null을 받는다.
직접 Python 호출에서 이진 float를 수량으로 변환하지 않으며, JSON 숫자를 읽을 때는 parse_float=Decimal을 사용한다.

Catalog 응답에는 현재 구조화된 구매 포장량·단위가 없다. packageSpecs는 CAT 응답 필드가 아니라
worker가 별도로 공급하는 검증된 메타데이터다. 상품 ID별 semanticId·quantity·unit·verified를 받는다.
공급 경로는 [generation-data.md](generation-data.md)에 있다. 포장량을 모르면 임의의 값을 넣지 않는다.
그 재료를 1개 살지, 실패로 둘지는 [수량 정책](quantity-policy.md)이 정한다.

선택 입력:

- `quantityPolicy`: 수량을 계산할 수 없을 때의 정책. 없으면 `ONE_SALES_UNIT`이다.
- `avoid`: 고르지 않을 상품의 알레르기 코드(`allergenCodes`), 상품명에 들어가면 안 되는 사용자의 말(`terms`),
  상품명과 연결된 재료 이름에서 찾을 알레르기 코드(`nameCodes`, 선택). `갑각류`면 `새우소스`도 찾는다. `비건`, `글루텐프리` 표시는 `nameCodes`에만
  적용하고 `terms`에는 적용하지 않는다. 이름으로 어떤 고기인지 알 수 없는 상품(`등심`, `소시지`)은 고기 표시도 `nameCodes`와 비교한다.
- 재료 줄의 `tags`: 정책이 쓰는 분류(`CONTAINER`, `SUPPORT`, `CORE`)와 어림한 무게 표시(`ESTIMATED`).
- 포장 메타데이터의 `otherSemanticIds`: 같은 상품이 다른 재료에도 연결될 때의 나머지 재료 ID.
이 샘플의 catalogResponses는 계산기가 소비하는 CAT-I01/I02 필드 발췌이며 전체 API 스키마의 대체물이 아니다.
skuId, 장바구니·주문 가능한 SKU 식별자 해석은 이번 계산 결과에 임의로 만들지 않는다.

## 계산 규칙

1. semantic ID가 없으면 INGREDIENT_UNMAPPED로 남긴다. 이름으로 임의 매핑하지 않는다.
2. pantryEligible=true이고 보유 semantic ID와 일치하는 재료만 구매 대상에서 제외한다.
   실제 레시피는 조미료·육수(`CONTAINER`)와 주재료(`CORE`)가 아닌 재료를 true로 표시한다. 보유 목록에 잘못된 ID가
   들어와도 고기나 요리 이름에 든 재료는 항상 산다. 보유 목록은 PREF-I01의 `pantry.items[].seasoningId`이며
   레시피의 `semanticId`와 같은 값이어야 한다. 이름으로 짐작해 맞추지 않는다.
   같은 조미료인데 ID가 다른 표기(`들깨가루`와 `들깻가루`)는 검수한 목록 `app/services/seasoning_names.py`에 있을 때만
   함께 제외한다. 목록에는 이름만 두고 ID는 비공개 레시피 파일에서 찾는다. 대응표는 preference의
   `preference.context.seasonings`에 있고, 대응이 없는 조미료를 가진 사용자는 PREF-I01 전체가 503이다.
3. 같은 semantic ID의 레시피 행은 단위(g·ml·ea)별로 합산한 뒤 목표 인원/기준 인분으로 스케일한다.
   단위가 섞이면 단위마다 상품을 따로 고르므로 한 재료가 두 항목이 될 수 있다.
4. g↔kg, ml↔L, ea↔개만 명시적 단위 표기로 처리한다. 밀도·큰술·한줌 등의 환산은 하지 않는다.
5. Fraction으로 필요량과 포장 수를 정확히 계산한다. requiredQuantity는 정수 문자열 또는
   '400/3' 같은 정확한 분수 문자열이며 unit과 함께 해석한다. 반올림된 표시값이 아니다.
6. ON_SALE + soldOut=false가 모두 확인되고 판매가 discountPrice가 양수일 때만 선택 가능하다.
   price는 정가이므로 판매가 누락 시 fallback으로 사용하지 않는다.
7. 포장량은 검증됨·동일 semantic ID·호환 단위여야 한다. 필요한 포장 수는 필요량/포장량의 올림이다.
   필요한 양을 환산할 수 없고 정책이 허용하면 판매 상품 1개를 산다. 계산할 수 있는 상품이 있으면 그중에서만 고른다.
   일부 줄의 양만 모르면 아는 양을 채우는 포장 수를 산다. 필요한 양을 아는데 포장량이 없으면 1개로 채우지 않는다.
   구분 기준은 [quantity-policy.md](quantity-policy.md)에 있다.
8. 동일 재료 후보 중 구매 포장 총액이 가장 작은 상품을 선택하고, 동점은 원형 문자열 productId 오름차순이다.
   정책 이름은 MIN_PURCHASE_COST_THEN_PRODUCT_ID_V1이다. 개인화 랭킹을 구현한 것은 아니다.
9. 두 재료가 같은 상품을 고르면 한 항목으로 합친다. 아는 양을 모두 더한 뒤 포장 수를 한 번만 구하므로
   재료 순서와 관계없이 결과가 같다.
10. 상품 후보를 모두 조회한 뒤 계산한다. 여러 재료에 연결된 상품의 판매가·판매 상태·sourceRevision이 조회마다 다르면
    전체를 한 번 다시 조회하고, 그래도 다르면 실패한다. 한 조합에 같은 상품의 두 가격을 섞지 않는다.
11. catalogVersion을 입력 판으로 고정한다. 다른 판이 섞이면 전체 계산을 실패시킨다.

부분 재료가 미해결이면 knownSubtotal만 제공하고 totalAmount는 null로 둔다.
후보 가격은 공급된 카탈로그 판의 값이며 실시간 결제 금액·재고 확보·배송비를 보장하지 않는다.
`avoid`가 있으면 표시된 알레르기 성분과 상품명으로 후보를 거르고 allergyAssessment=DECLARED_LABELS_ONLY를 남긴다.
없으면 NOT_PERFORMED다. 표시가 없는 상품은 확인된 것이 아니다.
결과가 SUCCEEDED여도 알레르기 안전성 승인을 뜻하지 않는다.

## 결과와 실패 코드

| 상태/코드 | 의미 |
| --- | --- |
| SUCCEEDED | 모든 구매 대상 재료의 수량·선택이 해결됨 |
| PARTIAL / NO_CANDIDATES | 정상 조회했지만 해당 재료 후보 0건 |
| PARTIAL / NO_SELECTABLE_CANDIDATES | 후보는 있으나 상태·가격·알레르기·단위 등으로 모두 제외 |
| PARTIAL / PACKAGE_SIZE_MISSING | 필요한 양은 알지만 고를 수 있는 상품의 포장량을 모름 (정책과 무관) |
| PARTIAL / INGREDIENT_UNMAPPED | semantic ID가 없는 재료 |
| PARTIAL / BASE_SERVINGS_UNKNOWN | 기준 인분이 없어 스케일 불가 (정책이 1개 구매를 막을 때) |
| PARTIAL / QUANTITY_UNKNOWN, UNIT_UNKNOWN, UNIT_UNSUPPORTED | 수량·단위를 확인할 수 없음 (정책이 1개 구매를 막을 때) |
| PARTIAL / INGREDIENT_UNIT_MISMATCH | 같은 재료를 여러 단위로 요구하는데 일부 단위로 파는 상품이 없음 (정책이 1개 구매를 막을 때) |
| FAILED / CATALOG_DATA_NOT_READY | 재료 사전·연결 공급 범위 미준비 또는 샘플 미제공 |
| FAILED / CATALOG_UNAVAILABLE | 기타 카탈로그 서비스 오류 |
| FAILED / CATALOG_RESPONSE_INVALID | 깨진 응답·잘못된 ID/가격 타입·중복 상품 ID 등 |
| FAILED / CATALOG_VERSION_MISMATCH | 입력에 고정한 카탈로그 판과 응답 판 불일치 |
| FAILED / CATALOG_PRODUCT_CHANGED | 다시 조회해도 같은 상품의 가격·판매 상태·revision이 재료마다 다름 |

candidateExclusions에는 SOLD_OUT, SALE_STATUS_UNKNOWN, SALE_STATUS_CONFLICT, PRICE_UNKNOWN,
PRICE_NOT_POSITIVE, SEMANTIC_ID_MISMATCH, ALLERGEN_CONFLICT, ALLERGEN_DATA_MISSING, EXCLUDED_TERM,
PACKAGE_* 등의 상품별 제외 근거를 남긴다. 필요한 양을 모르거나 조미료라서 1개를 사는 재료는 포장량을 검사하지 않는다.
공급 실패 시 이전 재료의 부분 선택을 완료된 조합처럼 반환하지 않고 items를 비우며 totalAmount=null이다.
미해결·실패 결과를 작업 실행 측에서 완료 조합으로 저장·공유하지 않도록 연결해야 한다.
이 상태·코드는 내부 계산 계약이며 공개 CMB-010/작업 상태 API를 변경하지 않는다.

## 작업 실행 측 호출 예시

```python
request = parse_calculation_input(worker_input)
result = await calculate_combination(request, provider)
# SUCCEEDED: 다음 저장/스냅샷 단계에 전달
# PARTIAL: 미해결 사유 보존, 완료 조합으로 확정하지 않음
# FAILED: error.code 보존 후 작업 실패/재시도 정책에 전달
```

검증된 0건 예시:

```json
{"status":"PARTIAL","totalAmount":null,"unresolved":[{"lineIds":["rice"],"semanticId":"SEM-SAMPLE-RICE","code":"NO_CANDIDATES"}],"error":null}
```

공급 미준비 예시:

```json
{"status":"FAILED","items":[],"totalAmount":null,"error":{"code":"CATALOG_DATA_NOT_READY","semanticId":"SEM-SAMPLE-RICE"}}
```

위 두 예시는 필드 발췌다. 전체 성공 결과는 tests/fixtures/combination/expected.json에 있다.

## 실행과 검증

저장소 루트 PowerShell에서:

```powershell
py -3.11 combination-service/scripts/calculate_combination.py --fixture combination-service/tests/fixtures/combination/sample.json
Push-Location combination-service
py -3.11 -m pytest tests/test_combination_calculator.py -v
Pop-Location
```

샘플은 2인분의 쌀 400g·닭고기 300g을 3인분으로 계산한다. 쌀은 250g 가상 상품 3개×1,000원,
닭고기는 500g 가상 상품 1개×4,500원이며 보유 소금은 제외된다. 총액은 7,500원이다.
모든 ID·상품·가격·메타데이터는 직접 작성한 가상 값이다. 원본 상품 파일과 외부 API는 읽지 않는다.
CLI 종료 코드는 SUCCEEDED=0, PARTIAL=1, FAILED/잘못된 입력=2다. 파일·DB·이벤트를 쓰지 않는다.

공용 Docker 빌드에는 기존 설정으로 새 모듈·스크립트·가상 fixture가 포함되어 테스트된다.
재고 수량 확인·SKU 해석은 후속 연동에서 확인해야 한다.
