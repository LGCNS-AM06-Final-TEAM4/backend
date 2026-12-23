# 이벤트 카드 연동

[명세 gid 104](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit?gid=104) · [공용 작업 #129](https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/129) · [FE #58](https://github.com/LGCNS-AM06-Final-TEAM4/frontend/pull/58)

2026-12-23 기준 #129 준비 문서만 공개된 상태다. 운영 연결 시 app.state.shopping_jobs에
Jobs 어댑터를 등록한다. 미등록 시 생성은 503으로 실패하며 가짜 작업을 만들지 않는다.

- CMB-004는 요청 행을 잠근 뒤 사용자·키별 명령에 요청 ID와 확정 revision을 고정한다.
  동일 키의 다른 판은 422다. 이전 판도 실행 중이면 다른 키를 409로 차단한다.
  start_cards는 동일 세션에 RUNNING 작업과 입력 스냅샷을 저장하고 커밋 뒤 실행한다.
  자체 커밋이나 사전 외부 발송은 금지한다. read는 동일 작업 ID로 최신 상태를 읽는다.
- CMB-006은 공용 저장소에서 type=EVENT_CARDS, jobId, requestId, status, stage, errorCode를
  반환한다. 카드 작업에는 조합 resultId를 만들지 않는다. 성공 시 네 카드를 함께 공개한다.
- CMB-010은 접수 트랜잭션에서 selected_card로 소유자·현재 카드 ID·판을 검사하고
  반환한 카드와 조건을 복사해 보관한다. jobId와 eventCardId는 별개다.
- FE에서 utterance → text, conditionChips[].label → conditions, eventCardId → id로 연결한다.
  type 순서대로 DUDU_PICK → dudu, SEASON → season, PERSONAL → custom, DEFAULT → classic이다.
  PENDING·FAILED에는 null을 반환하므로 기본 이미지를 사용한다.
- 실연동 검증은 #107과 #129 반영 뒤 PostgreSQL에서 동시 접수, 커밋 실패 롤백,
  카드 생성 → 상태 조회 → 카드 선택 → 조합 생성을 확인한다. 현재 테스트는 주입한 저장소를 사용한다.

## CMB-007 취소

공용 저장소의 transition은 작업 ID, 소유자, 현재 RUNNING 조건을 단일 UPDATE로 검사하고
변경 행이 한 건일 때만 True를 반환한다. DELETE는 성공 시 CANCELED를 커밋한다.
#129 워커는 publish_if_running을 트랜잭션 안에서 호출한다. 같은 조건으로 SUCCEEDED를
선점한 경우에만 persist(session)에서 결과, resultId와 필요한 발행 기록을 저장한다.
예외는 트랜잭션 밖으로 전파해 상태까지 롤백한다. 실패 처리 및 단계 변경도 RUNNING
조건을 지켜야 한다. 외부 전송은 커밋 이후에만 수행한다.
