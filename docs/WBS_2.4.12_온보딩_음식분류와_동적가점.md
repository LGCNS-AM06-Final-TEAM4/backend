# [2.4.12] 온보딩 선호 음식 매핑 및 동적 가점

[이슈 #314](https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/314) · preference-service · 기본 모드 OFF

개인화가 해금된 사용자의 선호 음식 6종을 검수한 상품에 연결한다. 추천 요청에서는 상품 ID와 판 정보만 조회한다. 상품 이름과 옵션은 오프라인 검수에서만 사용한다. Catalog 속성 사전, API, DB 스키마, 행동 학습 입력은 유지한다.

## 계산

[PersonalPlanner](../preference-service/src/main/java/com/yorijori/preference/service/PersonalPlanner.java)는 기존 노출·안전·판매 조건을 통과한 상품에서만 [FoodMapping](../preference-service/src/main/java/com/yorijori/preference/service/FoodMapping.java)을 사용한다.

- 선택한 favoriteFoodIds와 상품의 foodIds가 하나라도 겹치면 O = 2.5 / max(10, 현재 epoch의 confirmed_like_count)다. 일치하지 않거나 미등록이면 0이다. 역순·중복·복수 선택에도 상품당 한 번만 계산한다.
- PersonalRanking이 기존 계수 0.5를 적용한다. 최종 가점은 좋아요 10회에 0.125, 30회에 약 0.04167, 100회에 0.0125다. Undo 후 다음 계획에서는 변경된 수를 읽고 Reset 후에는 새 epoch와 해금 상태를 확인한다.
- 가격·행동·유사도 계산과 4·7·10번째 인기 탐색 우선순위는 유지한다. 동결된 노출 근거는 수정하지 않는다. 개인화 계산에 사용한 분류판과 정책은 내부 selection의 mappingVersion, onboardingPolicy(dynamic-like-v1), onboardingLikes, onboarding에 남는다. 기존 정책 5.11 및 행동 속성 기반 문구와 분리한다.

## 검토표 생성

Python 3.10 이상, 표준 라이브러리만 필요하다. 저장소 루트에서 실행하며 파일 경로는 예시다. 원본과 검수 파일은 저장소 밖에서 관리한다. 출력 파일이 이미 있으면 덮어쓰지 않는다.

```powershell
$tool = "preference-service/tools/food_mapping/generate.py"
$zip = "../dy-department-json-v2.0.7-lite.zip"
python $tool $zip ../food-draft.json
```

[생성기](../preference-service/tools/food_mapping/generate.py)는 압축 파일의 manifest.json, products.jsonl, attribute-dictionary.json을 읽고 제품 파일 해시와 검수된 사전 integrated-numeric-v1.1.0의 버전·해시를 확인한다. 사전이 바뀌면 ID·부서·의미를 다시 검수하고 상수와 규칙을 함께 갱신한다. 판매 후보의 상품 유형, 매칭 허용 속성, 대괄호 표기와 공백을 제거한 상품명을 대조한다. 브랜드 단독·알레르기 표기·가격으로 음식을 유추하지 않는다.

| 선호 음식 | v2.0.7 검토 후보 | 주요 판정 기준 |
|---|---:|---|
| KOREAN | 153 | 한식 유형, 멸치볶음, 8821과 국물 메뉴명 또는 검수 재료 조합 |
| BUNSIK | 77 | 김밥·떡볶이 유형 또는 8110과 분식명. 국물떡볶이와 물떡 구분 |
| CONVENIENCE | 92 | 만두·딤섬·컵밥 등 기존 유형 또는 8111과 만두류 이름 |
| PARTY | 2 | 9452와 홈파티 치즈 플래터, 9099와 홈파티 마른안주 플래터 |
| DESSERT | 430 | 검토한 디저트·간식 유형 |
| LUNCH_BOX | 13 | 도시락 유형 또는 8106과 도시락 이름. 용품·반찬 제외 |

767건은 운영 승인 수가 아니다. 상품명 규칙의 새 일치·탈락과 분류 오타를 이전 판과 대조한다. 물떡과 쫄볶이는 단건도 후보로 두며 육개장 갈비탕은 한식 한 번으로 합친다. 소스와 떡구이 표기가 있는 분식은 별도 확인한다. 떡구이 떡볶이 4종은 옵션 전체가 같은 음식에 해당하는지, 정통쌀떡볶이는 소스 단품인지 확인한다. 파티용 조리 재료는 자동 편입하지 않는다.

## 발행

1. 동일 원본의 검증 완료 CAT-I05 응답을 페이지 끝까지 수집한다. 응답의 data에서 catalogVersion과 manifest를 유지하고 같은 판의 items를 모두 합친 JSON을 준비한다. 운영 접근 권한이 있는 환경에서 원본과 발행판의 출처, 상품명·옵션·수정판을 대조한다. 생성기는 CAT-I05를 직접 호출하거나 원본 상품 버전을 임의로 채우지 않는다.
2. 아래 첫 명령으로 실제 판이 연결된 검토표를 만든다. 원본만 사용한 draft는 발행할 수 없다. 상품 ID는 문자열로 유지한다. 사전, 전체 항목 수, 상품 중복, 후보 누락, 대표 유형, 매칭 속성 불일치 시 생성을 중단한다. 판매 제외 상품은 싣지 않는다.
3. 검토표의 decision만 변경한다. 기본 HOLD는 보류, REJECT는 제외, APPROVE는 일반 승인, manual=true인 행은 검수 후 MANUAL_APPROVE로 승인한다. 보류·제외는 발행되지 않는다. 승인이 한 건도 없으면 실패한다. 원본·규칙·판·상품 버전이 바뀌면 검토표를 새로 만든다.
4. 두 번째 명령으로 분류판을 만든다. 변경 시 새 version을 부여한다. 출력한 SHA-256을 승인된 배포 설정에 기록한다. 분류판 버전은 CAT-I05 홈 카테고리의 mappingVersion과 별개다.

```powershell
python $tool $zip ../food-review.json --snapshot ../cat-i05.json
python $tool $zip ../food-release.json --snapshot ../cat-i05.json --review ../food-review.json --version foods-001
```

실행 파일은 schemaVersion 문자열 1, catalogVersion, dictionaryVersion, mappingVersion과 entries 배열을 갖는다. 한 상품당 한 행으로 productId, productVersion, productTypeId, requiredAttributeIds, foodIds를 담는다. 승인된 카드가 여러 개면 필수 속성의 합집합과 카드 목록으로 합친다. 이름과 검토 메모는 실행 파일에 포함하지 않는다.

## 설정과 복구

Spring 설정 예시다. 승인된 파일을 읽기 전용으로 배포하고 프로세스를 재시작한다.

```yaml
preference:
  food-mapping:
    mode: OBSERVE
    file: /config/food-release.json
    sha256: "<발행 시 출력한 파일 SHA-256>"
```

| 모드 | 동작 |
|---|---|
| OFF | 기본값. 파일을 읽지 않고 기존 preference.ranking 설정과 응답을 유지한다. |
| OBSERVE | 기존 순위를 반환한다. PersonalPlanner의 DEBUG 로그에 분류판, 적격 후보 수와 일치 수만 남긴다. |
| ACTIVE | 기존 속성 비율 대신 동적 가점만 사용한다. 공용 사전이나 개인화가 비활성화되어 있으면 이를 강제로 켜지 않는다. |

파일 해시·형식·카드·필수값·중복 검증 실패 시 분류판을 사용하지 않는다. 현재 발행판과 사전·상품 버전·대표 유형·필수 속성 중 하나라도 맞지 않으면 해당 판 전체의 동적 가점이 0이 된다. 새 상품판으로 바뀌면 승인 분류판도 함께 교체한다. 이전 동작이 필요하면 OFF로 복귀 후 재시작한다.

운영 적용 전에는 실제 소분류가 포함된 CAT-I05와 안전 메타데이터, 사용자 제약을 확인한다. 소분류가 없는 상품은 기존 선택 정책에서 건너뛴다. 독립 상품판과 집중 사용자의 순위 및 디저트 집중도를 검증한 뒤 활성화한다.

## 테스트

```powershell
python preference-service/tools/food_mapping/test_generate.py
.\gradlew.bat :preference-service:build
```

PostgreSQL 18 통합 테스트는 Docker가 필요하다. [분류 테스트](../preference-service/src/test/java/com/yorijori/preference/service/FoodMappingTest.java)에서 63개 조합과 빈 선택, 버전·안전·비활성 회귀를 확인한다. [추천판 통합 테스트](../preference-service/src/test/java/com/yorijori/preference/service/CatalogSyncPostgresTest.java)에서 테스트용 판, 실제 저장된 선호 음식과 좋아요 수를 사용해 순위와 점수를 검증한다.
