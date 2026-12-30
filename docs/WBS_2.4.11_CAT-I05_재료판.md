# WBS 2.4.11 · CAT-I05에 재료사전 적재 버전 싣기

추천용 발행판(API-CAT-I05)의 `manifest`에 `ingredientReleaseVersion`을 추가했다. 속성 사전 버전이 같아도 재료사전이 바뀌었는지 취향서비스가 알 수 있다. 상품서비스 로컬 구현이며 공유 API 명세서, 취향서비스, 운영 설정은 바꾸지 않았다. DDL 변경도 없다.

발행판은 [WBS 2.3.10](WBS_2.3.10_추천용발행판.md), 재료 적재는 [재료사전 적재](WBS_2.4.11_재료사전적재.md)를 본다.

## 필드

| 항목 | 내용 |
| --- | --- |
| 이름과 형식 | `ingredientReleaseVersion`, 문자열 `ingredient-{적재한 파일의 SHA-256 소문자 64자}` |
| 뜻 | 이 발행판의 재료 정보가 이 적재 파일의 내용 그대로다 |
| 없을 때 | 필드 자체가 없다. `null`이나 빈 문자열은 보내지 않는다 |

```json
{
  "dictionaryVersion": "attribute-1", "dictionaryContentSha256": "…", "popularityVersion": "batch-1",
  "mappingVersion": "home-category-v1.0", "itemCount": 4, "manifestHash": "…",
  "ingredientReleaseVersion": "ingredient-…"
}
```

기존 여섯 필드와 `items`의 구조와 값은 그대로다. 필드가 없는 `manifest`는 변경 전과 같아 발행판 버전도 같다. 기본 설정(`SEARCH_INGREDIENT_DATA_READY=false`)에서는 배포해도 새 판이 생기지 않는다.

## 싣는 조건

마지막 적재 기록 하나만 본다. 아래를 모두 만족해야 싣고, 이전 기록으로 대신하지 않는다.

1. `SEARCH_INGREDIENT_DATA_READY=true`다.
2. 마지막 적재 기록이 `PUBLISHED`고, 기록의 속성 사전·상품 데이터 버전이 현재와 같다.
3. 전체 연결 수와 검수한 모든 상품의 재료 ID·근거가 기록과 같다.
4. 버전이 기록의 `contentSha256`과 맞고, 현재 재료 데이터의 해시가 적재할 때 남긴 `appliedContentSha256`과 같다.

| 상황 | 상품의 `ingredientInfoStatus` | `ingredientReleaseVersion` |
| --- | --- | --- |
| 모두 일치 | 상품별 검수 상태 | 있음 |
| 설정 꺼짐, 기록 없음, 철회, 버전 다름, 연결 수 다름 | 모두 `INCOMPLETE` | 없음 |
| 일부 상품의 연결만 다름 | 그 상품만 `INCOMPLETE` | 없음 |
| 재료 이름·별칭·검수 원문이 바뀜, 적용 해시가 없음 | 상품별 검수 상태(기존 동작) | 없음 |

### 적용 해시

파일 해시만으로는 적재한 뒤 DB가 바뀐 것을 알 수 없다. 그래서 적재 마지막에 활성 재료, 별칭, 연결, 상품별 검수 기록 전체의 SHA-256을 적재 기록의 `manifest.appliedContentSha256`에 남기고 발행할 때 다시 계산해 비교한다. 내부 값이라 API로 내보내지 않는다. 비활성 재료는 이전에 적재한 파일에 따라 달라지므로 넣지 않는다.

이 값은 한 번 남기면 바꾸지 않는다. 값이 없는 이전 기록은 같은 파일을 다시 적재하면 채워진다.

## 받는 쪽이 지킬 것

- **재료판이 바뀌었는지는 `ingredientReleaseVersion`으로 판단한다.** `dictionaryVersion`은 같을 수 있다. `manifestHash`는 `items`만의 해시라 별칭만 바뀐 파일이면 같다. 발행판의 `catalogVersion`은 달라진다.
- **필드가 없으면 재료판을 모르는 것이다.** 이전 재료판이 유지된다거나 못 먹는 재료를 안전하게 거를 수 있다고 추정하지 않는다. 일부 상품이 `COMPLETE`여도 마찬가지다.
- 필드가 있어도 상품별 `ingredientInfoStatus`는 그대로 확인한다. `INCOMPLETE`의 빈 배열은 재료가 없다는 뜻이 아니다.
- 버전이 같다는 것은 같은 파일이라는 뜻이다. 서로 다른 두 버전에서 재료 ID의 뜻이 같은지는 알려 주지 않는다. 재매핑에는 승인된 대응표가 따로 필요하다.
- 값은 불투명한 문자열로 비교하고, 순서나 최신 여부를 추정하지 않는다. 이전 파일을 다시 적재하면 이전 값으로 돌아온다.
- 알레르기 상태(`safetyInfoStatus`)와는 관계가 없다.

## 적재, 철회, 재적재

| 순서 | 다음 발행 결과 |
| --- | --- |
| A 적재 | A 버전 |
| 같은 속성 사전에서 재료 ID를 바꾼 B 적재 | `dictionaryVersion`은 그대로, `ingredientReleaseVersion`은 B |
| B 철회 | 필드 없음, 모든 상품 `INCOMPLETE`. A로 자동 복귀하지 않음 |
| A 다시 적재 | A 버전. 내용이 처음과 같으면 `catalogVersion`도 처음과 같음 |
| B 다시 적재 | 거부. 고친 파일은 해시가 달라 새 버전이 됨 |

적재와 철회는 다음 발행(기본 10분 간격) 때 반영된다. 이미 발행한 판의 내용은 바뀌지 않으므로 그 전에는 철회한 재료판이 실린 추천판이 계속 나간다. 발행 조건에 걸려 새 판이 나오지 못할 때도 같다. 바로 멈춰야 하면 그 재료판이 실린 추천판도 함께 철회한다.

```sql
SELECT catalog_version, status, published_at FROM catalog.catalog_release
 WHERE starts_with(catalog_version, 'rec-') AND manifest->>'ingredientReleaseVersion' = 'ingredient-…';
```

추천판을 철회하면 자동 발행도 멈춘다. 다시 시작하는 방법은 [WBS 2.3.10](WBS_2.3.10_추천용발행판.md)의 "발행과 철회"를 따른다.

## 배포와 복구

1. 공유 API 명세에 선택 필드 추가를 승인받아 반영한다. 아직 하지 않았다.
2. 상품서비스를 배포한다. 현재 취향서비스는 필요한 필드만 읽어 새 필드를 무시한다(`CatalogVerifier`, `CatalogReader` 코드로 확인했고 두 서비스를 함께 띄워 보지는 않았다).
3. 필드를 읽고 재매핑하는 취향서비스를 배포한다. 필드가 없는 동안에도 동작해야 한다.
4. 승인된 재료 파일과 대응표가 준비되면 재료를 적재한다. 이전에 적재한 기록이 있으면 같은 파일을 다시 적재해 적용 해시를 채운다.
5. `SEARCH_INGREDIENT_DATA_READY=true`로 바꾼다.

3보다 5를 먼저 하면 재료 ID 변경을 모르는 취향서비스가 새 재료 ID를 받을 수 있으므로 순서를 바꾸지 않는다.

문제가 있으면 `SEARCH_INGREDIENT_DATA_READY=false`로 되돌린다. 다음 발행부터 필드가 빠지고 모든 상품의 재료가 `INCOMPLETE`가 된다. 상품서비스를 이전 버전으로 되돌려도 DDL이 같고, 적재 기록에 남은 `appliedContentSha256`은 이전 코드가 읽지 않는다. 다만 이전 버전은 필드를 싣지 않으므로 설정이 켜져 있으면 재료 ID는 나가고 버전만 빠진다. 취향서비스는 위 규칙대로 재료판을 모르는 것으로 처리해야 한다.

## 한계

- 합성 데이터로만 확인했다. 승인된 재료 파일과 대응표가 없어 운영에서 켤 수 없고, 미승인 후보 474종은 쓰지 않았다.
- 적용 해시는 실수나 누락을 찾기 위한 것이다. DB 쓰기 권한으로 데이터와 해시를 함께 바꾸면 찾지 못한다.
- 철회한 추천판과 `items`가 같아도 `ingredientReleaseVersion`이 다르면 다른 추천판이다. 재발행을 다시 시작하기 전에 원인 데이터를 고쳤는지 확인한다.
- 검증 시점의 DB 전체를 비교하므로 일부 상품만 어긋나도 필드가 빠진다. 같은 파일을 다시 적재하면 재료·별칭·연결은 복구된다.
- 상품 일괄 조회(API-CAT-I03)와 조합용 후보 조회(API-CAT-I02)는 바꾸지 않았다. 두 API는 재료판과 철회를 알리지 않는다.

## 확인

`./gradlew :catalog-service:build --max-workers=2` (Java 17, PostgreSQL 테스트는 Docker 필요)

| 확인한 것 | 테스트 |
| --- | --- |
| 기록 없음, 설정 꺼짐, 기존 필드 보존 | `ingredientInfoStatusFollowsEachProductReview` |
| 같은 사전에서 재료 ID 변경, 이전 판 불변 | `ingredientIdChangeUnderTheSameDictionaryIsANewRelease` |
| `items`가 같은 재료판 변경 | `fileThatChangesNoItemStillChangesTheRelease` |
| 철회와 재적재 | `revokedReviewDoesNotFallBackAndReloadingRecovers` |
| 연결·기록 불일치 | `invalidLinkMakesOnlyThatProductIncomplete`, `unverifiableReviewMakesEveryProductIncomplete` |
| 이름·별칭·검수 원문·해시 불일치 | `changedDictionaryOrRecordHidesOnlyTheReleaseVersion` |
| 적용 해시의 재현과 이전 기록 채우기 | `appliedContentHashDependsOnlyOnTheFile`, `recordWithoutAppliedHashIsFilledByReloadingTheSameFile` |
