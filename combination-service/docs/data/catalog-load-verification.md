# 2.1.9 초기 상품 적재 대조와 CAT-I02 후보 검증

S3 적재 기본 규칙은 [배치 계약](s3-catalog-batch-contract.md)으로 확정했다.
새 준비 도구는 실제 업로드를 하지 않고 manifest·파일·업로드 계획을 생성한다.
실제 업로더의 증빙을 받은 후 기존 batch-evidence의 S3 단계에 연결한다.

이 도구는 #103의 `summary.json`과 같은 배치의 S3·Catalog 담당자가 제공한 **로컬 증거 파일**을 대조한다.
S3 업로드, Catalog DB 접속/적재, 실제 HTTP 호출, 추천 정책 변경은 하지 않는다.
저장소 규칙에 따라 다른 서비스 DB를 직접 조회하지 않고 Catalog 담당자가 배치별 집계를 제공한다.
원본 상품 JSONL·상품명·이미지·가격·근거 원문은 커밋하지 않는다.

## 1. #103 기준 건수

`validation_baseline(summary)`가 `catalog-validation-v1.1`의 집계 계약을 검사한다.

- 원천 행 수 = 적재 가능 상품 행 수 + 적재 오류 상품 행 수
- 적재 가능 상품 행 수 = 추천 가능 상품 행 수 + 적재 가능하지만 추천 제외인 상품 행 수
- 추천 제외는 적재 실패가 아니므로 S3 적재 예상 건수에서 다시 빼지 않는다.
- duplicateProductRows는 중복 ID에 속한 **행 수**이며 서로 다른 ID의 개수가 아니다.
- ingredientUnmappedLinkRows는 레시피 재료 연결 행 수다. 상품 수와 더하거나 빼지 않는다.
- findingCounts/reasons는 사유 발생 수다. 한 상품에 여러 사유가 붙을 수 있다.
- 재료 연결 검사를 제공하지 않았다면 미매핑은 0이 아니라 null이다.

검증기의 건수 등식, 사유별 합계, 원천 records 및 SHA-256을 재검사한다.
원천 파일을 재검증하거나 요약 파일을 외부 원본과 독립적으로 인증하는 것은 아니다.

## 2. 같은 배치의 S3·Catalog 집계

입력 예시는 `tests/fixtures/catalog_load/batch-evidence.json`이다. 이 파일은 **가상 계약 예시**이며
실제 S3/DB 관측값이 아니다. 실제 파일은 저장소 밖 또는 무시되는 reports 디렉터리에 보관한다.

```json
{
  "evidenceKind": "LOCAL_EXPORT",
  "batchId": "LOAD_BATCH_ID",
  "sourceSha256": "#103 summary.sources.products.sha256의 실제 64자리 값",
  "catalogVersion": "CATALOG_VERSION",
  "s3": null,
  "catalogDb": null
}
```

단계별 집계를 제공할 때 null을 다음 객체로 바꾼다.

```json
{
  "batchId": "LOAD_BATCH_ID",
  "sourceSha256": "동일 원천 SHA-256",
  "catalogVersion": "CATALOG_VERSION",
  "scope": "BATCH_PRODUCT_ROWS",
  "productRows": 3,
  "differenceReasons": []
}
```

S3의 productRows는 이 배치에서 업로드한 **상품 레코드 수**다. S3 객체/파일 개수나 바이트 수가 아니다.
Catalog DB도 전체 테이블 COUNT가 아닌 동일 배치·버전의 상품 행 수를 받아야 한다.
batchId/sourceSha256/catalogVersion이 다르면 건수가 같아도 비교를 거부한다.
S3는 적재 가능 건수와, DB는 관측된 S3 상품 행 수와 비교한다.

누락된 단계는 NOT_PROVIDED이며 관측 건수와 차이는 null이다. S3가 없으면 DB를 제공해도
연속 대조는 UPSTREAM_NOT_PROVIDED다. 누락을 0건 또는 성공으로 처리하지 않는다.
실제 차이는 `관측 - 예상`의 부호를 유지한다. 예를 들어 DB가 1행 적으면:

```json
{"code":"IMPORT_REJECTED_ROW","delta":-1}
```

사유의 delta 합계가 실제 차이와 같을 때만 DIFFERENCE_EXPLAINED다. 부호를 바꾸거나 같은 사유를
중복 제공하면 검증되지 않는다. 설명이 있다는 것이 해당 누락을 업무적으로 승인했다는 뜻은 아니다.

COUNTS_MATCHED/DIFFERENCES_RECORDED는 **제공된 로컬 집계의 대조 결과**다.
모든 리포트에 remoteAccessPerformed=false, rowIdentityVerified=false를 남긴다.
같은 건수라도 상품 집합이 바뀔 수 있으므로 원본과 DB의 전 상품 ID 동일성을 보장하지 않는다.
실제 exporter/importer 작업 기록과 버전 고정된 S3 manifest는 담당자가 별도로 보관해야 한다.
비밀키, 접속 문자열, 서명 URL을 batchId나 사유 코드 등에 넣지 않는다.

## 3. 대표 재료의 CAT-I02 계약

Catalog 담당자가 내부 인증 정책에 따라 응답을 캡처한 뒤 아래 메타데이터와 함께 로컬 파일로 제공한다.
이 도구는 X-Internal-Key를 읽거나 출력하지 않는다. 응답 저장 시 인증 헤더를 포함하지 않는다.

```json
{
  "batchId":"LOAD_BATCH_ID",
  "sourceSha256":"동일 원천 SHA-256",
  "catalogVersion":"CATALOG_VERSION",
  "semanticId":"검증할 표준 재료 ID",
  "queryIngredient":"쌀",
  "sourceProductIds":["0001002"],
  "response":{"httpStatus":200,"body":{"success":true,"data":{"items":[]},"error":null}}
}
```

sourceProductIds에는 동일 적재 가능 배치에서 확인한 **원형 문자열 ID**를 제공한다.
queryIngredient는 이 대표 계산 입력의 재료명과 동일하게 기록한다. 별칭으로 조회했다면
검증된 semanticId를 유지하면서 대표 입력의 표시명도 해당 별칭으로 맞춘다.
후보가 원형 ID 목록에 포함되는지, 요청 재료가 `ingredients[].semanticId`에 연결되는지,
catalogVersion이 고정 버전과 같은지 확인한다. root semanticId만 같고 ingredients 연결이 없으면 거부한다.
판정은 캡처 파일과 제공된 ID 목록에 대한 검증이며, 원격 DB의 해당 관계를 실시간 재조회한 것은 아니다.

기존 #128의 CAT-I02 파서와 계산기를 그대로 사용한다.
200의 items=[]는 READY_EMPTY, 503 INGREDIENT_DATA_NOT_READY는 DATA_NOT_READY로 분리한다.
판매 상태·가격 미확인·품절은 후보 선택 제외 사유로 남긴다. 상태가 미확인인 데이터를 판매 가능으로 바꾸지 않는다.

리포트는 ID, semantic 연결 여부, 판매 상태, 가격 확인 여부, 버전, 제외 코드와 구매 수량만 출력한다.
상품명·이미지·실제 가격·원본 응답 본문은 내보내지 않는다. 알레르기 안전성을 판정하지 않는다.

## 4. packageSpecs와 SKU 공급 확인

현재 `CandidateResponse.Item` / `ProductBatchResponse.Item`에는 구조화된 포장량·단위 및 skuId가 없다.
따라서 CAT-I02의 상품명·attributes를 근거 없이 해석해 포장량으로 사용하지 않는다.
별도로 검증된 #128의 입력 예시는 다음과 같다(실제 상품이 아닌 **가상 상품**).

```json
{
  "packageSpecs": {
    "0001002": {
      "semanticId":"SEM-SAMPLE-RICE",
      "quantity":"250",
      "unit":"g",
      "verified":true
    }
  }
}
```

동일 후보로 packageSpecs를 공급한 경우와 비운 경우를 모두 계산한다.
필요량 600g / 검증된 포장량 250g은 구매 수량 3팩이다.
포장 정보가 없거나 미검증이면 PARTIAL과 PACKAGE_SPEC_UNVERIFIED를 남기며 임의로 1팩을 채우지 않는다.
공급한 정보 자체가 미검증·단위 불일치·수량 미확인이면 공급 사례도 미해결로 남는다.

Catalog 담당자에게 확인할 항목:

1. 포장 용량·단위의 정본 필드, 검수 기준, 공급 범위와 버전. 임의 신규 DB 컬럼은 만들지 않는다.
2. 상품 옵션별 포장량과 옵션 가격의 연결 키. productId 하나로 여러 옵션 용량을 합치지 않는다.
3. `ProductDetailResponse.options[].skuId`는 이미 코드에 있으나 후보 API에는 없다.
   조합에 사용할 SKU/옵션을 어느 내부 계약으로 공급할지, 옵션 필수 여부와 기본 SKU 선택 정책.
4. 선택한 SKU의 판매가·품절·재고와 계산에 사용한 상품 가격의 일치 여부.
5. 원천 가격/판매 상태 null 처리와 파생 추천 후보 정책. 이번 도구는 이를 수정하지 않는다.

검증된 포장 정보만 수량 계산에 사용하며 SKU를 productId에서 생성하지 않는다.
위 확인 사항은 리포트의 openContracts에도 남긴다.

## 실행

프로젝트 루트, Python 3.11 및 프로젝트 가상환경에서:

```powershell
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/verify_catalog_load.py --demo ready
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/verify_catalog_load.py --demo empty
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/verify_catalog_load.py --demo not-ready
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/verify_catalog_load.py --demo missing-stages
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/verify_catalog_load.py --demo difference
```

가상 summary는 원천 6행·적재 가능 3행·오류 3행·중복 2행·추천 제외 2행·연결 미매핑 1행이다.
가상 SHA는 형식 확인용 고정값이며 실제 원천 파일을 계산한 해시가 아니다.
데모 결과는 verificationMode=SYNTHETIC이다. 실제 적재 검증으로 PR에 보고하지 않는다.

실제 파일을 받으면:

```powershell
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/verify_catalog_load.py `
  --summary C:/PRIVATE_REPORTS/summary.json `
  --batch-evidence C:/PRIVATE_REPORTS/batch-evidence.json `
  --candidate-evidence C:/PRIVATE_REPORTS/candidate-evidence.json `
  --calculation-input C:/PRIVATE_REPORTS/representative-calculation.json
```

calculation-input은 #128의 엄격한 입력 형식이며 대표 재료 한 줄만 포함한다.
가상 ready 입력은 기존 sample.json의 쌀 400g·2인분을 3인분으로 계산하므로 600g이다.
실제 입력에서는 계산 requestId/eventCardId/레시피와 버전·재료·인원·포장 사전을 검증된 값으로 공급한다.
LOCAL_EXPORT로 실행해도 원격 조회를 수행했다는 뜻은 아니다.

종료 코드: 0=제공된 건수/후보 계약 대조 완료(검증된 0건 포함),
1=단계 누락·미설명 차이·후보 미준비/오류, 2=입력 오류.
0이어도 포장/SKU 미확인 항목의 해결이나 적재 완료 승인을 뜻하지 않는다. 계산 status와 openContracts를 함께 본다.
원본·증거 파일을 변경하거나 출력 파일을 자동 생성하지 않는다. 필요하면 stdout을 로컬 검토용으로 저장한다.

```powershell
Push-Location combination-service
python -m pytest tests/test_catalog_load_verification.py -v
python -m pytest -v
Pop-Location
```

2026-12-23 검증: Python 3.11.18 전체 pytest 152개·하위 검증 138건 통과,
이 중 신규 배치/후보 검증 29개 포함. Node 테스트 7개, 변경 Python 파일 Ruff 검사 및 diff 검사 통과.
실제 S3·Catalog DB·CAT-I02 실서버의 배치 증거는 아직 제공되지 않아 실제 적재 완료 판정은 보류한다.
