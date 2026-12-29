# WBS 2.4.11 · 상품서비스 재료사전 적재와 검증

검수한 재료사전 파일 하나로 `catalog.ingredient`, `ingredient_alias`, `product_ingredient`를 한 트랜잭션에서 바꾼다. V2 스키마를 그대로 쓰며 마이그레이션은 없다. 기본값은 꺼짐이다.

## 실행

| 환경 변수 | 값 |
| --- | --- |
| `INGREDIENT_IMPORT_ENABLED` | `true`면 서버가 켜질 때 적재한다 |
| `INGREDIENT_IMPORT_FILE` | 서버가 읽을 수 있는 JSON 파일 경로 |
| `INGREDIENT_IMPORT_SHA256` | 승인한 파일의 SHA-256(소문자 HEX). 파일과 다르면 적재하지 않는다 |

성공하면 재료·별칭·상품·연결 건수와 제외 건수를 로그에 남긴다. 실패하면 오류 건수와 앞의 20건을 로그에 남기고 기존 데이터로 계속 서비스한다. 여러 서버가 함께 켜져도 한 번만 바뀐다.

## 파일

파일은 전체 상태다. 파일에 없는 재료는 비활성이 되고, 없는 별칭과 연결은 지워진다. 이전 파일을 다시 넣으면 그 상태로 돌아간다.

```json
{
  "schemaVersion": "ingredient-import-1",
  "dictionaryVersion": "이미 PUBLISHED인 상품 속성 사전 버전",
  "catalogVersion": "검수할 때 본 상품 데이터 버전",
  "ingredients": [
    {"semanticId": "SEM-SHRIMP", "canonicalName": "새우", "approvalStatus": "APPROVED", "aliases": ["쉬림프"]}
  ],
  "products": [
    {"productId": "001", "reviewStatus": "VERIFIED", "labelText": "새우(국산), 정제수", "reviewer": "검수자",
     "reviewedAt": "2026-12-29T00:00:00Z", "ingredients": [{"semanticId": "SEM-SHRIMP", "evidenceText": "새우(국산)"}]},
    {"productId": "01", "reviewStatus": "UNVERIFIED"}
  ]
}
```

추천용 발행판은 상품이 쓰는 속성·재료 사전이 하나일 때만 발행한다. 그래서 재료는 이미 발행한 속성 사전 버전에 넣는다. `dictionary_release.content_sha256`은 취향서비스가 속성 사전 파일과 대조하는 값이라 바꾸지 않고, 재료 파일의 해시는 적재 기록에 따로 남긴다.

## 제외와 거부

`UNAPPROVED` 재료, `UNVERIFIED` 상품과 그 상품의 연결은 넣지 않고 건수만 센다. 다음은 하나라도 있으면 파일 전체를 거부한다.

- 발행되지 않은 사전 버전, 속성 정의가 없거나 상품이 쓰지 않는 사전 버전(알레르기 사전 등)
- 현재와 다른 상품 데이터 버전, 없거나 삭제된 상품. 파일에 없는 상품의 연결도 지우므로 삭제되지 않은 모든 상품의 버전이 `catalogVersion`과 같아야 한다. `products`가 빈 배열이어도 확인한다
- 모르는 필드, 문자열이 아닌 ID, 재료·별칭·상품·연결 중복, 필수값 누락, 승인한 재료가 0개인 파일
- 상품 속성 ID와 같은 `semanticId`
- 띄어쓰기를 빼면 같은 이름이 두 재료를 가리킴
- 이미 있는 `semanticId`의 표준명이 바뀜. 사용자 제약이 이 ID로 저장돼 있어 새 ID가 필요하다
- 검수한 상품이 파일에 없거나 승인하지 않은 재료를 가리킴
- 재료 근거(`evidenceText`)가 원재료 표시 원문(`labelText`)에 없음. 상품명이나 분류는 근거로 받지 않는다

## 변경분 조회

상품 조회 응답에 나오는 재료(연결, 대표 재료, 재료 이름, 사용 여부, 사전 버전)가 달라진 상품만 `product.updated_at`을 바꾼다. 근거만 바뀌면 응답이 같아 바꾸지 않는다. `source_revision`은 원천 데이터의 버전이라 그대로 둔다. `source_crawled_at`이 없는 상품은 상품 표시 조회(API-CAT-I06)의 `observedAt`도 이 시각이 된다.

## 확인된 빈 목록과 미확인

적재 기록은 `catalog_release`에 `ingredient-{파일 SHA-256}` 버전으로, 상품별 상태는 `catalog_release_item.payload`에 남는다. `published_at`이 가장 늦은 기록이 현재 상태다. 추천용 발행판이 이 상태를 읽는다([WBS 2.3.10](WBS_2.3.10_추천용발행판.md)). 검수한 상품에는 재료 ID 전체(`ingredientIds`)도 남겨 발행할 때 현재 연결과 비교한다. 재료가 없으면 빈 배열이다.

| 상품 | `ingredientInfoStatus` | 연결 |
| --- | --- | --- |
| 검수했고 재료가 있음 | `COMPLETE` | 있음 |
| 검수했고 사전에 있는 재료가 없음 | `COMPLETE` | 없음 |
| 검수하지 않음 | `INCOMPLETE` | 없음 |
| 파일에 없음 | 기록 없음. 미확인으로 본다 | 없음 |

잘못 승인한 파일은 아래처럼 철회하면 다시 적재되지 않는다. 마지막 기록을 철회하면 추천용 발행판은 이전 기록으로 돌아가지 않고 모든 상품을 `INCOMPLETE`로 내보낸다. 철회만으로는 재료 데이터가 바뀌지 않으므로 이전 파일이나 고친 파일을 이어서 적재한다.

```sql
UPDATE catalog.catalog_release SET status = 'REVOKED' WHERE catalog_version = 'ingredient-…';
```

## 남은 일

- 적재한 연결은 상품 일괄 조회(API-CAT-I03)의 `ingredients`에 바로 나온다. 이 API는 `SEARCH_INGREDIENT_DATA_READY`를 보지 않는다.
- 상품 일괄 조회와 조합용 후보 조회(API-CAT-I02)는 상품별 확인 상태와 철회를 보지 않는다.
- 현재 재료 후보(474종)는 운영 미승인이고 `semanticId`도 없어 이 형식의 승인 파일이 아직 없다.
- 운영 서버에 파일을 전달하는 방법은 정하지 않았다. `infra/aws/base/catalog_load_check.sql`은 상품과 재료 연결을 0건으로 예상하므로 재료 적재 뒤에는 그 줄이 "다름"으로 나온다.
- 취향서비스의 기존 못 먹는 재료 제약 재매핑은 별도 작업이다.

## 확인

`./gradlew :catalog-service:test --tests "*IngredientImport*"` (PostgreSQL 테스트는 Docker 필요)
