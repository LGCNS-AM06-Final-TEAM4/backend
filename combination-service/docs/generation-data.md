# 2.5.7 실제 레시피 데이터와 Catalog 상품 연결

샘플을 끈 상태에서 조합을 만들 때 필요한 데이터, 준비 순서와 실패 동작을 정리한다.
레시피와 상품 원본은 공개 저장소에 넣지 않는다. 저장소에는 형식, 코드, 직접 지어낸 테스트 데이터만 있다.

## 무엇을 어디서 읽나

| 데이터 | 공급 |
| --- | --- |
| 레시피, 재료 연결, 포장량, 상황별 추천 목록 | 비공개 파일 `generation-data.json` (`GENERATION_DATA_PATH`) |
| 상품 후보, 판매가, 판매 상태, 알레르기 표시 | 실행할 때마다 Catalog CAT-I02 |
| 상세 화면의 현재 가격 | Catalog CAT-I01 (기존과 같음) |

포장량은 CAT-I02의 필드가 아니고 #172의 S3 실제 확인도 끝나지 않았다. 그래서 상품 배치 버전과 함께 고정한 파일로 공급한다.
파일의 `catalogVersion`과 CAT-I02가 돌려준 상품의 버전이 다르면 `CATALOG_VERSION_MISMATCH`로 실패한다.
상품을 새 배치로 바꾸면 파일도 그 배치로 다시 만들어야 한다.
포장량은 상품명, 판매 단위, 용량 속성에서 한 가지로 읽히는 값만 규칙으로 뽑았다. 사람이 상품마다 확인한 값은 아니다.

## 파일 형식

`app/services/generation_data.py`의 `Source`가 형식을 검사한다. 모르는 필드, 없는 재료·상품을 가리키는 값이 있으면
전체를 거부하며 오류에 데이터 내용을 출력하지 않는다. 지어낸 예시는 `tests/generation_data_sample.py`에 있다.

| 필드 | 내용 |
| --- | --- |
| `formatVersion`, `catalogVersion` | `generation-data-v1`, 상품 배치 버전 |
| `recipes[]` | 요리 이름, 기준 인분과 근거, 자동 추천 여부, 재료 줄 |
| `recipes[].lines[]` | 레시피 재료 이름, `semanticId`, 수량과 단위(g·ml·ea, 모르면 null), 정책 태그 |
| `ingredients{semanticId}` | CAT-I02로 조회할 재료명, 제외 조건에 쓸 말, 연결된 상품 ID |
| `products{상품 ID}` | 포장량(모르면 null), 알레르기 표시 |
| `situations[]` | 상황 이름과 어울리는 레시피 ID |
| `sourceRecipes`, `excludedRecipes` | 원본 수와 제외 사유별 건수 |

`semanticId`는 Catalog `ingredient.semantic_id`와 같아야 한다. 이름만 같고 ID가 다른 상품은 고르지 않는다.

## 2026-12-25 데이터

| 항목 | 수 |
| --- | ---: |
| 원본 레시피 | 4,148 |
| 사용 가능 | 3,865 |
| 제외: 연결할 상품이 없는 재료가 있음 | 242 |
| 제외: 육수 종류를 확인하지 못함 | 37 |
| 제외: 레시피 검토에서 제외 | 3 |
| 제외: 살 재료가 없음 | 1 |
| 사용 가능한 레시피의 재료 / 연결된 상품 | 667 / 3,379 |
| 연결된 상품 중 포장량을 아는 상품 | 2,831 |

- 맛이 꽤 달라지거나 알레르기 위험이 생기는 대체는 연결하지 않고 레시피를 제외했다.
- 원본 레시피가 재료를 빠뜨렸거나 넓게 적은 경우가 있다(면이 없는 파스타, 삼겹살 요리의 "돼지고기").
  요리 이름에 있는 재료가 재료 목록에 없는 요리는 최대 312개, 그중 자동 추천은 120개다. 이름 비교로만 셌고 아직 고치지 않았다.
- 재료 연결은 상품명을 읽고 정한 초안이다. 상세 페이지와 원재료는 확인하지 않았고 다른 사람의 검수도 남아 있다.

## 레시피를 고르는 순서

1. 제외 재료나 알레르기와 맞지 않는 레시피를 뺀다. 재료만 빼고 요리를 만들지는 않는다.
   - 재료 이름, 요리 이름, 재료 분류, 재료 자체의 알레르기 코드를 본다.
   - 재료의 알레르기 코드는 이름 규칙으로 정하고, 연결된 상품의 절반 이상에 표시된 코드도 더한다.
     절반을 넘을 때만 막도록 바꾸면 튀김가루의 달걀·우유 같은 차단이 풀리므로 기준을 낮추지 않는다.
   - 그 조건에서 고를 수 있는 상품이 하나도 안 남는 재료가 있어도 뺀다.
2. 요리를 말했으면 이름이 그 요리로 끝나는 레시피, 없으면 이름에 들어 있는 레시피를 찾는다.
   여러 요리를 말했으면 모두 있어야 한다. 하나라도 없으면 다른 요리로 바꾸지 않고 503이다.
3. 요리를 말하지 않았으면 상황 목록에서 고른다. 맞는 상황이 없으면 자동 추천이 가능한 전체에서 고른다.
4. 원문에 인분이 있는 레시피, 인기순, ID순으로 정렬하고 카드 네 종류에 앞의 네 요리를 하나씩 준다.
   같은 입력이면 항상 같은 결과다.

제외 조건과 알레르기 코드는 작업에 함께 고정되고, 워커가 상품을 고를 때 한 번 더 검사한다.
이때 제외 재료는 상품명으로만 본다. 상품의 알레르기 표시까지 보는 것은 알레르기로 입력한 조건뿐이다.
한 글자 제외 재료(`게`, `무`)는 다른 말에 섞이기 쉬워 레시피 단계에서만 거르고 상품명으로는 거르지 않는다.

재료 하나에 연결된 상품은 100개까지다. CAT-I02가 한 번에 100개까지만 주고 다음 쪽이 없어서, 더 많으면 파일을 거부한다.

### 알레르기 검사의 한계

상품에 적힌 알레르기 표시와 이름으로만 거른다. 표시가 없는 상품은 안전하다고 확인된 것이 아니다.
상품 검색은 표시가 없는 상품을 모두 숨기지만, 여기서 그렇게 하면 표시가 거의 없는 채소와 고기를 살 수 없다.
그래서 이름 규칙(`NAME_ALLERGENS`)을 더하고, 결과에는 `allergyAssessment=DECLARED_LABELS_ONLY`를 남긴다.
항목의 `allergyChecked`는 계속 false다.

## 실패 동작

| 상황 | 결과 |
| --- | --- |
| 파일이 없거나 형식이 틀림 | 접수 503 `GENERATION_INPUT_NOT_READY` |
| 조건에 맞는 레시피가 없음, 요청한 요리가 없음 | 접수 503 `GENERATION_INPUT_NOT_READY` |
| 완제품으로 차리기(`PREPARED`) | 접수 503 `GENERATION_INPUT_NOT_READY` (완제품 데이터는 아직 없음) |
| Catalog 재료 연결이 준비되지 않음 | 작업 실패 `CATALOG_DATA_NOT_READY` |
| Catalog 오류, 내부 키 불일치 | 작업 실패 `CATALOG_UNAVAILABLE` |
| 상품 배치 버전이 다름 | 작업 실패 `CATALOG_VERSION_MISMATCH` |
| 상품 후보, 판매가가 없음 | 작업 실패 `COMBINATION_INCOMPLETE` |

## 켜는 순서

1. Catalog에 상품을 적재한다.
2. Catalog 담당자가 재료 사전(`dictionary_release`, `ingredient`, `ingredient_alias`)과 `product_ingredient`를 적재한다.
   비공개 데이터를 만들 때 같은 연결로 적재용 SQL도 함께 나온다. combination은 Catalog DB에 쓰지 않는다.
3. Catalog에 `SEARCH_INGREDIENT_DICTIONARY_VERSION`과 `SEARCH_INGREDIENT_DATA_READY=true`를 넣는다.
4. combination의 API와 워커에 같은 `GENERATION_DATA_PATH`를 넣고, 워커를 이렇게 실행한다.

   ```bash
   python -m app.workers.generation --candidate-factory app.services.generation_sources:create_candidates
   ```

로컬 Compose에서는 `infra/local/.env`에 `GENERATION_DATA_DIR`(파일이 있는 저장소 밖 폴더)와 Catalog 설정 두 개를 적는다.
`GENERATION_DATA_PATH`가 있으면 샘플보다 먼저 쓴다. AWS에서 파일을 두는 위치와 권한은 이 이슈 범위가 아니다.
