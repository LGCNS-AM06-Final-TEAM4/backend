# WBS 2.4.13 비동기 추천과 카드 공급

[이슈 #289](https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/289) · [공유 API PREF-012](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=102&range=F15:J15)

## 클라이언트 사용 순서

1. PREF-011에서 현재 카드와 다음 카드를 최대 두 장 받는다. 실제 표시가 끝나면 기존 PREF-026으로 현재 카드만 노출 처리한다.
2. `GET /api/v1/home/cards?sessionId=...&scopeGeneration=...&cursor=...&size=10`으로 뒤를 선취한다. 응답의 nextCursor는 마지막으로 받은 카드 바로 뒤를 가리킨다. 인기순 목록 PREF-013의 커서와 구별한다. 선취 응답으로 현재 카드를 덮어쓰지 않는다.
3. 재접속, refetchRequired, 명령 응답 유실 시 cursor를 생략한다. 최신 epoch, scopeGeneration, authorityRevision, pendingActionId와 현재 카드부터 복구한다. 화면 인계는 PREF-011 takeover 절차를 따른다.
4. stagedSafety가 있으면 해당 safetyActionId로 PREF-027을 재시도한다. 접수된 원본 카드는 숨긴다. 대기 중에는 cards가 비어도 exhausted=false일 수 있다. PREF-012는 이전 Pending을 확정하지 않는다.

공유 명세의 기본 size는 10이다. 구현에서는 요청당 1~20장, 선취 범위는 보호 카드 두 장과 최대 두 페이지로 제한했다. 범위가 바뀌면 STALE_SCOPE, 활성 연결에서 찾을 수 없는 커서는 CURSOR_INVALID다. 미준비는 503 CARDS_NOT_READY로 재시도하고, 같은 판의 평가가 끝나고 남은 후보가 없을 때만 빈 페이지에 exhausted=true를 반환한다. 이미 받은 카드가 있으면 마지막 카드까지 진행할 수 있다.

## 계산과 발행

- 2.4.11의 `preference.snapshot.enabled=true` 설정에 연동한다. 일반 프로필·찜·확정 행동 변경은 내 취향에서만, 안전 조건 변경은 인기순과 내 취향 모두에서 재계산한다. 트랜잭션에 갱신 필요 상태를 기록하고 커밋 뒤 계산한다. 같은 프로세스에서 사용자당 한 번만 실행하고 실행 중 변경은 다음 한 번으로 병합한다. 작업자 2개, 대기열 256개다. 포화·재시작·실패 시 다음 조회에서 DB 상태를 다시 읽는다.
- 사용자 잠금 안에서 세션과 예약을 읽고 잠금을 해제한 뒤 2.4.12 선정과 CAT-I06 표시 조회를 수행한다. 발행 직전 사용자·세대·세션·범위·제약·행동 판, 노출과 예약, 이전 snapshotId를 다시 대조한다. 다른 프로세스와의 경합도 이 단계에서 걸러낸다. 사용자별 계산 병합은 인스턴스 단위다.
- 현재와 다음은 보호하고 뒤의 READY 슬롯은 재선정할 수 있다. 일반 재계산 시 보호 카드 토큰과 최초 근거를 유지한다. 안전 검증 실패는 보호보다 우선한다. 준비가 늦은 슬롯을 건너뛰지 않는다. 실제 노출 전에 예약은 다양성 이력과 순번에 가상 반영만 한다.
- 기존 recommendation_snapshot, swipe_session.navigation_state, swipe_slot.delivery_context를 사용한다. 새 DB 마이그레이션이나 외부 호출 계약 변경은 없다.

## PR #291 리뷰 반영과 상태 전이

| 발생 조건 | 처리 및 회귀 검증 기준 |
|---|---|
| 마지막 선취 페이지 소진 | PREF-012가 빈 페이지를 반환해도 아직 표시할 카드가 있으면 PREF-019는 503이다. 내 취향에서 다음 슬롯이 없고 마지막 노출이 수락된 뒤 유효한 소진 판과 안전 접수 여부를 확인한다. 같은 세션 재개 후에도 요약이 가능해야 한다. |
| CAT-I06 지연·실패 | 갱신 중에도 기존 판의 안전한 READY 예약은 순서대로 승격한다. 보호 카드 뒤의 교체는 새 판 발행이 성공할 때만 수행한다. 준비된 카드가 없으면 재시도한다. |
| 카드 1·3·5에 같은 재료가 있을 때 1에서 못 먹어요 접수 | 카드 2를 유지하고 무효화된 카드 3으로 향하는 연결을 해제한다. 재선정 결과는 4·6이며 인기순과 내 취향 모두 검증한다. |
| 다음 슬롯이 PREPARING | 이후 후보를 먼저 사용하지 않는다. 같은 슬롯이 READY가 되면 유효성과 안전을 확인해 원래 토큰으로 재개한다. |
| 계산 중 Undo·연속 스와이프·범위 전환·초기화 | 지연된 응답으로 이전 판을 발행하지 않는다. 복원 토큰, 현재 카드, 실제 노출 이력과 새 세대가 유지되는지 확인한다. |
| 추천 색인 사용 중단 | 지연된 표시 응답을 폐기하고 이전 판의 카드를 다시 공급하지 않는다. 실제 철회 응답 처리는 별도의 동기화 테스트가 담당한다. |

프론트 연동 시 PREF-011 첫 묶음은 최대 2장이므로 nextCursor로 PREF-012를 호출한다. CURSOR_INVALID(409) 발생 시 이전 커서를 버리고 같은 활성 세션에서 커서 없이 복구한다. 공유 API 에러 표의 CURSOR_INVALID 추가는 별도 반영 대상이다.

## 검증과 후속 확인

`./gradlew :preference-service:test --tests '*RecommendationQueueTest' --tests '*SwipePostgresTest' --tests '*CatalogSyncPostgresTest'`로 요청 병합, 커서 재조회, 안전 접수 복구, 표시 응답 역전, 확정 후 비동기 발행, 목록 기준 상품 이후 순서를 검증한다.

PostgreSQL 18과 Catalog API 대역을 사용한다. 실제 Catalog의 소분류 공급과 사전 재매핑, v2.0.7-lite의 I05·I06 연동, Gateway·프론트 표시 인계 및 다중 인스턴스 부하 검증은 별도다. 테스트 건수는 성능이나 추천 정확도 측정값이 아니다.
