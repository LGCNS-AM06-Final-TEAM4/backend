# WBS 2.4.13 비동기 추천과 카드 공급

[이슈 #289](https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/289) · [공유 API PREF-012](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=102&range=F15:J15)

## 클라이언트 사용 순서

1. PREF-011에서 현재 카드와 다음 카드를 최대 두 장 받는다. 실제 표시가 끝나면 기존 PREF-026으로 현재 카드만 노출 처리한다.
2. `GET /api/v1/home/cards?sessionId=...&scopeGeneration=...&cursor=...&size=10`으로 뒤를 선취한다. 응답의 nextCursor는 마지막으로 받은 카드 바로 뒤를 가리킨다. 인기순 목록 PREF-013의 커서와 구별한다. 선취 응답으로 현재 카드를 덮어쓰지 않는다.
3. 재접속, refetchRequired, 명령 응답 유실 시 cursor를 생략한다. 최신 epoch, scopeGeneration, authorityRevision, pendingActionId와 현재 카드부터 복구한다. 화면 인계는 PREF-011 takeover 절차를 따른다.
4. stagedSafety가 있으면 해당 safetyActionId로 PREF-027을 재시도한다. 접수된 원본 카드는 숨긴다. 대기 중에는 cards가 비어도 exhausted=false일 수 있다. PREF-012는 이전 Pending을 확정하지 않는다.

공유 명세의 기본 size는 10이다. 구현에서는 요청당 1~20장, 선취 범위는 보호 카드 두 장과 최대 두 페이지로 제한했다. 범위가 바뀌면 STALE_SCOPE, 활성 연결에서 찾을 수 없는 커서는 CURSOR_INVALID다. 미준비는 503 CARDS_NOT_READY로 재시도하고, 같은 판의 평가가 끝나고 남은 후보가 없을 때만 빈 페이지에 exhausted=true를 반환한다. 이미 받은 카드가 있으면 마지막 카드까지 진행할 수 있다.

## 계산과 발행

- 2.4.11의 `preference.snapshot.enabled=true` 설정에 연동한다. 프로필·찜·확정 행동·안전 변경 시 트랜잭션에 갱신 필요 상태를 기록하고 커밋 뒤 계산한다. 같은 프로세스에서 사용자당 한 번만 실행하고 실행 중 변경은 다음 한 번으로 병합한다. 작업자 2개, 대기열 256개다. 포화·재시작·실패 시 다음 조회에서 DB 상태를 다시 읽는다.
- 사용자 잠금 안에서 세션과 예약을 읽고 잠금을 해제한 뒤 2.4.12 선정과 CAT-I06 표시 조회를 수행한다. 발행 직전 사용자·세대·세션·범위·제약·행동 판, 노출과 예약, 이전 snapshotId를 다시 대조한다. 다른 프로세스와의 경합도 이 단계에서 걸러낸다. 사용자별 계산 병합은 인스턴스 단위다.
- 현재와 다음은 보호하고 뒤의 READY 슬롯은 재선정할 수 있다. 일반 재계산 시 보호 카드 토큰과 최초 근거를 유지한다. 안전 검증 실패는 보호보다 우선한다. 준비가 늦은 슬롯을 건너뛰지 않는다. 실제 노출 전에 예약은 다양성 이력과 순번에 가상 반영만 한다.
- 기존 recommendation_snapshot, swipe_session.navigation_state, swipe_slot.delivery_context를 사용한다. 새 DB 마이그레이션이나 외부 호출 계약 변경은 없다.

## 검증과 후속 확인

`./gradlew :preference-service:test --tests '*RecommendationQueueTest' --tests '*SwipePostgresTest' --tests '*CatalogSyncPostgresTest'`로 요청 병합, 커서 재조회, 안전 접수 복구, 표시 응답 역전, 확정 후 비동기 발행, 목록 기준 상품 이후 순서를 검증한다.

PostgreSQL 18과 Catalog API 대역을 사용한다. 실제 Catalog의 소분류 공급과 사전 재매핑, v2.0.7-lite의 I05·I06 연동, Gateway·프론트 표시 인계 및 다중 인스턴스 부하 검증은 별도다. 테스트 건수는 성능이나 추천 정확도 측정값이 아니다.
