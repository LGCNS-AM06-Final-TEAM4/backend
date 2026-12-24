# WBS 2.4.4 취향 프로필과 홈 안전 제약

[공유 WBS 67행](https://docs.google.com/spreadsheets/d/1QUaSXXpdjc8veppYj1H6SUFwyQuC_sKAjVPCjSWDol4/edit#gid=1070010060&range=B67:J67) · [PREF-004·005](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=102&range=A9:P10) · [PREF-I03](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=102&range=A39:P39)

## 마이 취향

GET /api/v1/preferences/me 응답의 Preference-Profile-Version을 편집 시작 시 보관한다. Preference-Epoch는 초기화 확인용 행동 세대다. 완료된 원본이 없으면 404 USER_NOT_FOUND다.

```http
PATCH /api/v1/preferences/me
Content-Type: application/json
Idempotency-Key: 24a63d31-4f8f-4de6-b08a-36f7718e49bb
If-Preference-Profile-Version: 1

{"householdSize":"ONE","cannotEatSemanticIds":[]}
```

성공하면 GET과 같은 본문과 현재 판을 반환한다. 위 요청이 첫 변경이면 Preference-Profile-Version은 2다. householdSize는 범주이며 조합 기본 인원은 유지한다. allergy를 보내면 전체를 교체하고 생략한 필드는 유지한다. cannotEatIngredients는 직접 등록 목록이며 cannotEatEntries는 현재 세대의 활성 SWIPE와 DIRECT를 합친다. readOnly.favoriteFoods는 온보딩의 foodId와 name을 사용한다.

키와 조건 판, 본문이 같으면 현재 원본을 다시 읽는다. 키 재사용 시 입력이 다르면 422, 조건 판 누락은 428, 판 충돌은 409다. 503 SAVE_RESULT_UNKNOWN은 같은 키로 재확인한다. 저장 시 사용자 행을 잠그고 원본 판, 명령 기록, 제약 변경과 필요한 EVT-003을 함께 커밋한다.

## 홈과 검색 연동

유효 제외 집합이나 안전 준비 상태가 바뀌면 constraint_version을 올린다. 준비된 미노출 슬롯 중 위반하거나 안전을 재확인할 수 없는 항목은 INVALIDATED로 바꾼다. 노출 이력은 유지한다. 홈 발행·복귀·노출 경로는 같은 사용자 행 잠금 아래 생성 시의 epoch와 constraint_version을 현재 값과 대조하고 이전 판 결과 및 INVALIDATED 슬롯을 공급하지 않아야 한다.

상품과 재료·알레르기 코드 대응이 검수된 배포에서만 preference.home.approved-dictionary에 catalog_replica_state.dictionary_version, preference.home.approved-safety-metadata에 recommendationV2.safetyMetadataVersion을 지정한다. 두 설정은 이번 구현에서 추가한 내부 기준이다. 미설정이면 안전 변경 시 미노출 준비 카드를 모두 차단한다. 상품 사본은 검증된 적용판의 source_payload.recommendationV2를 사용한다. 운영 판 값과 코드 대응은 테스트용 예시로 설정하지 않는다.

GET /internal/v1/users/{userId}/allergens는 내부 키를 검증한다. 사용자 직접 입력 원문과 재료는 제외한다. 미응답, 미매핑, 사전 판 불일치는 503 SAFETY_CONTEXT_NOT_READY다. Catalog의 검색 사전 설정은 온보딩 정규 코드 판과 일치해야 한다.

## 검증 범위

Java 17과 Docker에서 `./gradlew :preference-service:test --tests '*ProfilePostgresTest'`로 PostgreSQL 18 테스트를 실행한다. Docker 미사용 시 skipped 여부를 확인한다. MockMvc와 테스트 전용 상품·슬롯으로 검증하며 실제 Gateway, Catalog 발행판, 홈 카드 공급 및 이벤트 소비까지 검증하려면 각 서비스 연동이 필요하다.
