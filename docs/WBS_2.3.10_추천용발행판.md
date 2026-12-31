# WBS 2.3.10 추천용 상품 발행판

공유 [API 명세서](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=103)의 API-CAT-I05를 따른다. V2 스키마의 `catalog_release`, `catalog_release_item`, `recommendation_publication`을 그대로 쓴다.

## GET /internal/v2/catalog/recommendation-snapshot

- 첫 요청은 `size`(1~500, 기본 500)와 `knownVersion`+`knownManifestHash`를, 다음 요청은 `cursor`만 보낸다.
- 끝까지 받을 때까지 처음 받던 발행판을 준다. 이미 같은 발행판이 있으면 `UNCHANGED`로 응답한다.
- 커서는 첫 페이지를 받은 때부터 24시간 동안 쓸 수 있고, 페이지를 넘겨도 늘어나지 않는다. 다음 발행판이 나온 뒤에도 이전 발행판을 24시간 보관한다.

| HTTP | code | 조건 |
| --- | --- | --- |
| 400 | VALIDATION_ERROR | 값 형식 오류, `cursor`와 다른 값을 함께 보냄, `knownVersion`과 `knownManifestHash` 중 하나만 보냄 |
| 401 | UNAUTHORIZED | `X-Internal-Key`가 없거나 틀림 |
| 409 | SNAPSHOT_REVOKED | `cursor`로 받고 있던 발행판이 철회됨. 또는 제공할 발행판이 없고 `knownVersion`이 철회된 발행판임 |
| 409 | SNAPSHOT_CURSOR_EXPIRED | 커서가 만료됐거나 발행판을 지움 |
| 503 | SNAPSHOT_NOT_READY | 제공할 발행판이 없고 `knownVersion`이 철회된 발행판도 아님 |

이미 적용한 발행판이 철회됐어도 새 발행판이 있으면 409 대신 새 발행판을 바로 준다. 첫 요청에서 409를 받으면 적용한 데이터를 더 쓰지 않고, 다음부터 `knownVersion` 없이 조회한다. 철회는 받는 쪽이 다음에 조회할 때 알 수 있다.

## 해시 확인

`items`를 받은 순서(상품 ID의 바이트 순서)대로 배열 하나로 합쳐 [RFC 8785](https://www.rfc-editor.org/rfc/rfc8785) JSON으로 바꾼 뒤 SHA-256을 계산하면 `manifest.manifestHash`와 같다. null인 필드도 포함한다. 예를 들어 `popularityScore`가 100.0이면 RFC 8785 표기는 `100`이다. 테스트가 API 응답만으로 이 계산을 다시 해 확인한다.

## 값의 출처

| 필드 | 값 |
| --- | --- |
| `recommendable` | 원천이 추천 불가로 정하지 않았고, 판매 중이고, 판매가가 있으면 true. 상품 데이터의 `project_candidate_eligible` 규칙을 현재 값으로 다시 계산한다 |
| `departmentId` | `product.department`. 부문 ID가 따로 없어 `34-한우_육우` 같은 원천 값을 준다 |
| `categoryId`, `homeCategoryId`, `categoryName` | 홈 카테고리 ID와 `category.name` |
| `subcategoryId` | `product.department`와 `category_path` 전체가 같은 줄을 소분류 경로대응표 v1.0(`subcategories.json`)에서 찾는다. 보류한 경로 3개와 표에 없는 경로는 null이고, preference는 그 상품을 취향 카드로 고르지 않는다. 새 분류를 `home-categories.json`에 넣을 때 이 표에도 넣는다 |
| `attributeIds` | 적재 배치 기록의 `preferenceMatchCandidateIds` 중 사전에서 `match_eligible`인 속성. 기록이 없으면 `product_attribute`에서 고른다 |
| `productTypeId` | 상품 속성과 배치 기록에서 종류가 `product_type`인 속성. 원본의 `product_type_id`에만 종류가 있는 상품(v2.0.3에서 698개)은 PR 216의 적재 SQL이 그 값을 넣지 않아 null이고, 원본에도 종류가 없는 상품이 10개 있다. preference는 이 값이 없으면 '비싸요'를 받지 못한다 |
| `safetyInfoStatus` | 상품 검색과 같은 규칙으로 알레르기 정보가 모두 검수됐으면 `COMPLETE`, 아니면 `INCOMPLETE`. 재료는 판단하지 않는다 |
| `ingredientInfoStatus` | `SEARCH_INGREDIENT_DATA_READY=true`이고 상품의 재료를 검수했으면 `COMPLETE`, 아니면 `INCOMPLETE`. 상품마다 정한다. **승인한 재료 파일을 적재하고 설정을 켜기 전에는 모두 `INCOMPLETE`라 못 먹는 재료로 상품을 거를 수 없다** |
| `ingredientIds` | 검수한 상품과 재료의 연결. `COMPLETE`인데 비어 있으면 사전에 있는 재료가 없음을 확인한 상품이다. `INCOMPLETE`면 항상 빈 배열이고, 재료가 없다는 뜻이 아니다 |
| `allergenIds` | 들어 있음과 들어 있을 수 있음을 합친 코드 |
| `allergens` | 알레르기 코드마다 `relationType`(`CONTAINS`, `MAY_CONTAIN`)과 `verificationStatus` |

적재 배치 기록은 PR 216의 적재 SQL이 `catalog_release_item.payload`에 남기는 값이다.

## 재료 확인 상태

마지막 재료 적재 기록([WBS 2.4.11](WBS_2.4.11_재료사전적재.md))과 현재 연결을 대조해 정한다. 확인할 수 없어도 발행은 멈추지 않고 `INCOMPLETE`와 빈 배열로 내보낸다. 멈추면 이전 판의 `COMPLETE`가 계속 나가기 때문이다. 이유는 상품을 읽을 때마다(10분) 로그 한 줄로 남긴다.

| 범위 | `INCOMPLETE`가 되는 경우 |
| --- | --- |
| 모든 상품 | 설정이 꺼짐, 적재 기록이 없음, 마지막 기록을 철회함, 기록의 사전·상품 데이터 버전이 현재와 다름, 전체 연결 수가 기록과 다름 |
| 그 상품만 | 기록에 없거나 검수하지 않음, 재료 ID가 기록한 재료 ID와 다름, 기록에 재료 ID가 없음, 연결 중 하나라도 재료가 비활성이거나 사전 버전·근거가 검수 기록과 다름 |

전체 연결 수와 상품별 재료 ID를 모두 비교한다. 연결이 다른 상품으로 옮겨지거나 같은 상품에서 다른 재료로 바뀌면 전체 수는 같기 때문이다. 상품별 재료 ID를 남기기 전에 적재한 기록은 확인한 상품도 `INCOMPLETE`로 내보낸다. 같은 파일을 다시 적재하면 기록이 채워진다.

상품 데이터 버전이 바뀌면 그 버전으로 검수한 파일을 적재할 때까지 모든 상품이 `INCOMPLETE`다. 상품이 쓰는 속성·재료 사전이 둘 이상이면 아래 조건에 걸려 발행하지 않는다.

## 발행과 철회

서버가 켜지고 1분 뒤부터 10분마다, [상품 변경 이벤트](WBS_3.2.1_상품변경이벤트.md)로 바뀐 상품의 번호를 올린 다음 상품을 읽어, 내용이 바뀌었으면 새 버전(`rec-`로 시작)을 발행한다. 버전은 내용으로 정하므로 같은 내용은 같은 버전이다. 끄려면 `RECOMMENDATION_PUBLISH_SCHEDULE_ENABLED=false`를 넣는다.

다음 중 하나라도 맞지 않으면 발행하지 않고 이유를 로그에 남긴다. 이미 발행한 판은 계속 제공한다.

- `SEARCH_DICTIONARY_VERSION`의 알레르기 사전이 `PUBLISHED`다. 이 값이 비어 있으면 발행 작업을 하지 않는다.
- 상품이 있고, 모든 상품의 데이터 버전(`catalog_version`)이 같고, 카테고리가 있다.
- 상품이 쓰는 속성·재료 사전이 하나뿐이고 `PUBLISHED`다.

잘못 발행했으면 아래처럼 철회한다. 그때부터 철회한 버전을 `knownVersion`으로 보낸 요청은 409, 나머지 첫 요청은 503이고 자동 발행도 멈춘다.

```sql
UPDATE catalog.catalog_release SET status = 'REVOKED'
 WHERE catalog_version = (SELECT catalog_version FROM catalog.recommendation_publication);
```

10분마다 발행하므로 같은 오류가 이전 발행판에도 있을 수 있다. 이전 판을 적용한 쪽은 그 판까지 철회해야 409를 받는다. 오류가 있는 상품으로 남아 있는 판을 확인하고, 같은 오류가 있는 버전을 모두 철회한다.

```sql
SELECT r.catalog_version, r.status, r.published_at, i.payload
  FROM catalog.catalog_release r JOIN catalog.catalog_release_item i USING (catalog_version)
 WHERE starts_with(r.catalog_version, 'rec-') AND i.product_id = '상품 ID'
 ORDER BY r.published_at DESC;

UPDATE catalog.catalog_release SET status = 'REVOKED' WHERE catalog_version IN ('rec-…', 'rec-…');
```

다음 판이 나온 지 24시간이 지나 지운 판은 철회할 수 없어 503으로 응답한다. 그 판을 아직 쓰는 서비스가 있으면 담당자에게 직접 알린다.

상품 데이터를 고친 뒤 아래를 실행하면 다음 예약 시각에 새로 발행한다. 철회한 것과 똑같은 내용은 다시 발행하지 않는다.

```sql
DELETE FROM catalog.recommendation_publication;
```

## 확인

`./gradlew :catalog-service:test --tests "*RecommendationSnapshotPostgresTest"` (Docker 필요)
