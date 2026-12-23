# WBS 2.4.8 1차 · 조합용 취향 컨텍스트

## 호출 계약

`GET /internal/v1/preferences/users/{userId}/combination-context`

- [공유 API 명세](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit?gid=100)의 preference-service I37·J37 메모(2026-12-23)를 [성공](../preference-service/src/test/resources/ai/context.schema.json)·[오류](../preference-service/src/test/resources/ai/error.schema.json) 계약으로 사용한다. 400과 401은 공유본의 VALIDATION_ERROR, UNAUTHORIZED를 적용했다. 기존 로컬 계약의 INVALID_REQUEST, UNAUTHENTICATED와 다르다.
- 내부망에서 공통 X-Internal-Key를 검증한다. 호출자가 대상 사용자를 확인해 경로에 지정한다. X-User-Id 또는 Principal이 함께 오면 동일 사용자만 허용한다. 공유 키만으로 호출 서비스를 개별 식별하거나 최종 사용자의 위임을 증명할 수 없다. 외부 Gateway 경로를 열지 않는다.
- 공통 래퍼 없이 JSON을 반환한다. 모든 응답에 Cache-Control: no-store, 성공 시 Preference-Profile-Version에 onboarding.revision을 보낸다. 오류는 400, 401, 403 FORBIDDEN, 404 ACCOUNT_NOT_AVAILABLE, 503 CONTEXT_NOT_READY이며 503만 재시도 가능하다. 제약 미확인을 빈 목록으로 처리하지 않는다.

## 조회 기준

- PostgreSQL REPEATABLE READ의 한 읽기 트랜잭션에서 기존 V2 테이블을 사용한다. user_preference가 없거나 privacy_operation에 차단 기록이 있으면 404다. 외부 Identity 실시간 확인은 수행하지 않는다.
- 온보딩 v1의 저장 인원을 우선하고 가구 범주 ONE, TWO, THREE_FOUR, FIVE_PLUS를 각각 1, 2, 3, 5로 환산한다. 단일 상황만 usageContext로 제공한다. 별도 식습관·비선호 설문 값은 미수집이므로 null이다.
- 현재 세대에서 확정 순번의 연속성, next_event_ord 및 확정 LIKE 수를 확인하고 원장에서 재계산한다. 각 채널 최근 7개 활동일을 독립적으로 선택한다. 일반 계산 정책은 poc-scoring-v1이다. 확정 순번대로 동결 속성에 나누고 같은 상품·일자에서 활성 찜 신호 1.5 중 LIKE 합을 초과한 부분만 상품 ID 순으로 더한다. 이전 세대 찜은 목록에만 남는다. 가격·일반 모달 관측은 일반 가중치에 합치지 않는다.
- 직접 등록한 재료 및 확정 못 먹어요는 confirmedExclusions, PENDING·STAGED_SAFETY는 pendingExclusions로 보낸다. 미확인 알레르기, 미검증 사전, 끊긴 안전 근거 또는 집계 오류는 503이다.

## 가격 비선호와 장애 추적 (PR #188)

- 일반 카드의 최초 노출 정보와 구형 카드의 복원 정보에 같은 검증을 적용한다. 구형 슬롯은 동일 판의 상품 사본을 우선 사용하고, 판이 바뀌었다면 서버가 보관한 원래 카드에서만 가격과 분류 쌍을 읽는다.
- 비싸요 요청에 부문·상품 유형 또는 저장 가능한 정수 원화 가격이 없으면 409 STALE_EXPOSURE를 반환한다. 앞선 Pending 확정, 신규 기록, 카드 이동 전에 거절한다. 다른 행동에는 가격 분류를 요구하지 않는다.
- 과거 확정 기록에서 부문·상품 유형이 누락되거나 공백이면 가격 채널의 최근 7개 활동일을 고르기 전에 해당 관측만 제외한다. 유효 관측이 없으면 가격 채널은 EMPTY다. 원장과 확정 순번은 유지한다. 임의 분류나 현재 상품판으로 복원하지 않는다. 분류가 유효한데 가격이 없거나 안전 정보가 미확인인 경우는 기존대로 503이다.
- 503 응답 본문의 traceId로 서버 경고 로그의 CONTEXT_NOT_READY를 검색한다. reason에 실패 분류만 기록하고 원문, 사용자 ID, 예외 메시지, 스택은 남기지 않는다.
- SwipePostgresTest에서 카드별 등록 → 다음 행동으로 확정 → 컨텍스트 조회를 확인한다. CombinationContextPostgresTest에서 과거 누락 기록과 로그 추적을 확인한다.

## 배포 및 후속 확인

- 적용된 catalog_replica_state.dictionary_version과 기존 preference.home.approved-dictionary가 일치해야 한다. 직접 등록 재료는 preference.onboarding.ingredients의 검수된 semanticId를 사용한다.
- 보유 표준 항목과 MAPPED 직접 입력을 합친다. preference.context.seasonings 목록의 각 항목에 dictionary-version, pantry-item-id, seasoning-id를 검수된 값으로 지정한다. 표준 보유 항목이 있는데 매핑이 없거나 모호하면 503이다. 보유 항목이 없으면 빈 목록이다. 미검수 직접 입력은 제외하고 원문을 전송하지 않는다. 운영 매핑과 동의어 규칙을 임의로 생성하지 않았다.
- 2.4.14의 저장·해제 경로 및 실제 사전 매핑, 3.4.3의 조합서비스 호출·소비와 503 처리, 운영 권한과 계정 수명 연계는 2차에서 확인한다. 원장 조회 비용은 이력 크기에 따라 증가할 수 있어 실데이터 성능 검증이 필요하다.

## 재현

Java 17과 Docker에서 `./gradlew :preference-service:test --tests '*CombinationContextPostgresTest'` 또는 `./gradlew build`를 실행한다. PostgreSQL 18 Testcontainers와 MockMvc를 사용한다. Docker가 없는 경우 통합 테스트가 생략될 수 있어 XML의 skipped 수를 확인한다. 테스트용 사전과 DB 데이터는 운영 설정으로 사용하지 않는다.
