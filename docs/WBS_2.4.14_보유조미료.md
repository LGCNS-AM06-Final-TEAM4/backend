# WBS 2.4.14 보유 조미료 관리

[이슈 #300](https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/300) · [공유 API 명세](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=102&range=A32:N34)

## 화면 연동 순서

로그인한 회원은 Gateway를 통해 요청한다. 아래 ID와 사전 버전은 테스트 예시이며 응답은 공통 ApiResponse의 data 부분만 표시한다.

1. PREF-030 `GET /api/v1/seasonings?category=BASIC&keyword=소`로 활성 표준 항목을 찾는다. 분류와 검색어는 각각 생략할 수 있다. 분류는 BASIC, PASTE, POWDER_SAUCE다. 검색 결과가 없으면 items는 빈 배열이다.

```json
{"items":[{"pantryItemId":"salt","name":"소금","category":"BASIC"}]}
```

2. PREF-031 `GET /api/v1/preferences/me/seasonings`로 현재 선택과 ETag를 읽는다. 첫 저장 전에는 `ETag: "0"`과 아래 결과를 받는다.

```json
{"items":[],"totalCount":0}
```

3. PREF-032로 전체 선택을 저장한다. 표준 행은 pantryItemId, 개인 행은 검수 이후에도 entryId로 구별하여 원문 name을 customNames에 넣는다. 유지할 항목도 포함한다. 빈 배열은 해당 종류를 모두 해제한다.

```http
PUT /api/v1/preferences/me/seasonings
Content-Type: application/json
If-Match: "0"
Idempotency-Key: 31843426-0f6f-4992-81a0-a5ca292b9788

{"pantryItemIds":["salt"],"customNames":["  집 된장 "]}
```

성공 시 `ETag: "1"`, `Applied-Pantry-Revision: 1`과 PREF-031과 같은 형식의 목록을 받는다.

```json
{
  "items": [
    {"pantryItemId":"salt","name":"소금","category":"BASIC","entryId":null,"mappingStatus":"MAPPED","dictionaryVersion":"p1"},
    {"pantryItemId":null,"name":"  집 된장 ","category":null,"entryId":"example-entry","mappingStatus":"UNMAPPED","dictionaryVersion":null}
  ],
  "totalCount":2
}
```

## 저장 및 재시도

- 저장은 사용자 행을 잠근 뒤 보유 상태, pantry_revision, command_receipt를 한 트랜잭션에서 갱신한다. 성공 기록에는 원문을 복제하지 않는다. 취향 초기화는 보유 항목과 판을 유지한다.
- 응답 유실이나 503 SAVE_RESULT_UNKNOWN이면 같은 키·조건·본문으로 재시도한다. 최초 적용 판이 1이고 이후 2로 수정됐다면 최초 판 헤더는 1, ETag는 "2"이며 현재 목록을 반환한다. 같은 키로 조건이나 내용을 바꾸면 422 COMMAND_PAYLOAD_MISMATCH다.
- 새 명령의 판이 다르면 409 VERSION_CONFLICT다. 다시 조회하고 사용자 선택을 확인한다. 필수 헤더 누락은 428 PRECONDITION_REQUIRED, 잘못된 항목은 400 INVALID_SEASONING, 변경 없음은 400 NO_CHANGES다.
- 개인 검색 키는 NFC 정규화 후 양끝 공백을 지우고 연속 공백을 한 칸으로 줄인다. 1~255자만 허용한다. 동일 표준 ID, 동일 개인 검색 키, 활성 표준명과 일치하는 신규 개인 입력, 검수된 보유 쌍의 신규 중복은 409 DUPLICATE_SEASONING이다. 사후 검수로 겹친 기존 두 경로는 각각 해제할 수 있다.

## 사전과 AI 연동

검색, 보관함 조회, 저장 검증과 PREF-I01은 활성 상태이며 BASIC, PASTE, POWDER_SAUCE 중 하나인 표준 항목만 사용한다. 사전에서 비활성화되거나 다른 분류로 이동한 항목은 다음과 같이 처리한다.

- 표준 보유 항목은 조회와 재시도 응답에서 제외한다. 조회만으로 DB를 변경하지 않는다. 다음 전체 교체 저장이 성공하면 제외된 보유 관계도 `owned=false`로 해제한다. 해당 ID를 다시 선택해 보내면 400 INVALID_SEASONING이다.
- 직접 입력한 항목은 원문과 entryId를 유지한다. 검수된 연결이 더 이상 유효하지 않으면 조회 시 STALE로 표시하고 표준 ID·분류·사전 버전은 null로 반환한다. 해당 연결은 AI 구매 제외에 사용하지 않는다.
- 사전 변경 작업에서도 영향받는 사용자의 보관함 판을 갱신해야 한다. 사전 변경 자체는 이 API의 범위 밖이다.

기존 preference 스키마를 사용한다. 표준 목록 1차 25종은 `V4__seed_pantry_items.sql`이 사전 판 `pantry-v1`로 넣는다. 레시피 재료 ID와의 대응표는 공개 저장소에 두지 않고 배포 환경의 비밀값 `SPRING_APPLICATION_JSON`으로 `preference.context.seasonings`에 넣는다. **대응표를 먼저 넣고 V4를 배포한다.** 대응표가 없으면 표준 조미료를 저장한 사용자의 PREF-I01이 503이다. 표준 목록에 있는 이름을 직접 입력하면 409 DUPLICATE_SEASONING이다. 직접 입력은 개인 보관함에만 저장하며 관리자 검수나 사전 발행 기능은 이 API에 포함하지 않는다.

개인 항목은 MAPPED, 양수 mapping_revision, 일치하는 활성 사전 쌍, 검수 근거를 모두 확인한다. 근거에는 method(EXACT_DICTIONARY, APPROVED_ALIAS, REVIEWED_MANUAL 중 하나), mappingPolicyVersion, evidenceRef, reasonCode가 필요하다. 검수 작업에서도 사용자 잠금과 보관함 판 갱신이 필요하다.

PREF-I01은 동일 쌍을 한 번만 사용한다. [2.4.8 설정](WBS_2.4.8_AI취향컨텍스트_1차.md)에 검수된 대응값이 없거나 모호하면 기존대로 503 CONTEXT_NOT_READY를 반환한다. 개인 원문을 AI에 전달하지 않는다. 실제 조합 결과의 구매 제외 여부는 운영 사전 및 조합서비스와 함께 별도 확인한다.

## 재현

Java 17과 Docker가 실행되는 환경에서 backend 루트 기준으로 실행한다. Docker가 없으면 PostgreSQL 테스트가 생략되므로 XML의 skipped 값도 확인한다.

```sh
./gradlew :preference-service:test --tests '*Seasoning*' --tests '*CombinationContextPostgresTest' --tests '*ResetPostgresTest'
./gradlew build
```
