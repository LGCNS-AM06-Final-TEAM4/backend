# WBS 2.4.9 2차 · 회원탈퇴 처리

[이슈 #359](https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/359) · [1차 취향 초기화](WBS_2.4.9_취향초기화_1차.md) · [이벤트 공통 규칙](../common-event/README.md)

Identity의 회원 탈퇴(EVT-001)를 받아 탈퇴 사용자의 취향 접근을 막고, 처리 결과(EVT-007)를 알린다. 공개 API와 DB 스키마는 바꾸지 않았다.

## 이벤트 계약

Identity `WithdrawalService`, `WithdrawalResultService`의 현재 코드와 대조했다.

| 항목 | EVT-001 수신 | EVT-007 발행 |
|---|---|---|
| 스트림 / eventType | `identity-events` / `UserWithdrawn` | `withdrawal-results` / `WithdrawalProcessed` |
| 대상 | `aggregateId` = userId | `withdrawal_request`, `aggregateId` = requestId |
| schemaVersion | `1` | `evt-007.v1` |
| payload | requestId, userId, withdrawnAt, lifecycleKey | requestId, serviceName, status, errorCode, processedAt |
| 기타 | consumer `preference-service.EVT-001` | revision은 FAILED 1, DONE 2 (order-service와 같음) |

- 재가입하면 Identity가 새 userId를 발급하므로 lifecycleKey는 userId와 같다. 다르면 격리한다.
- 같은 스트림의 `ProfileChanged`는 받지 않으므로 `events.ignored`에 적었다.
- outbox에 `EVT-003` 이름으로 쌓인 기존 기록은 발행 대상에 넣지 않았다. 정한 이름(`PreferenceConstraintChanged`)과 달라 별도 작업에서 다룬다.

## 처리 순서

모든 단계는 온보딩, 행동 저장, 초기화(Reset), 점수 재구축과 같은 `user_preference` 행을 잠근다. 행이 없으면 빈 행을 만들어 첫 온보딩과도 순서를 맞춘다.

1. 봉투와 payload를 검증한다.
2. `privacy_operation`에 `BLOCKED`를 저장하고 **먼저 커밋한다**. 이후 단계가 실패해도 차단은 남는다.
3. `LOCAL_DONE`, inbox 기록, EVT-007 `DONE` outbox를 한 트랜잭션으로 커밋한다.
4. 이미 `LOCAL_DONE`인 요청이 다시 오면 상태는 그대로 두고 같은 eventId의 결과만 다시 보낸다.

Reset은 같은 계정의 세대를 올리고 행동 기록을 지우는 기능이고, 탈퇴는 계정 수명을 끝내는 기능이다. 먼저 잠금을 얻은 Reset은 완료되고, 차단이 커밋된 뒤의 Reset은 403이다.

## 실패와 복구

| 상황 | 처리 | 복구 |
|---|---|---|
| DB·Valkey 장애, 교착, 잠금 대기 초과 | 결과를 보내지 않고 풀릴 때까지 재시도 | 자동. 재기동해도 ACK하지 않은 이벤트부터 이어서 처리 |
| `BLOCKED` 이후 그 밖의 오류 | 차단 유지, EVT-007 `FAILED`(`DATA_INTEGRITY_ERROR` 또는 `WITHDRAWAL_PROCESS_FAILED`), inbox에는 남기지 않음 | Identity가 같은 eventId로 최대 5번(1분, 5분, 30분, 2시간, 12시간) 다시 보냄 |
| `BLOCKED`를 저장하지 못하는 오류 | 5번 시도 후 격리. **차단도 결과도 없음** | 운영자가 재발행 |
| 잘못된 이벤트, 기존 탈퇴 기록과 ID가 어긋난 이벤트 | 바로 격리. 상태와 데이터를 바꾸지 않음 | 원인 확인 후 재발행 |

**격리된 이벤트는 자동으로 복구되지 않는다.** Identity는 결과를 보낸 적 없는 서비스를 재시도 대상으로 보지 않으므로 탈퇴 요청은 `PENDING`으로 남는다. 다른 서비스의 `FAILED` 때문에 같은 이벤트가 다시 올 수는 있지만 이를 기다리지 않는다.

1. ERROR 로그(`처리할 수 없는 이벤트를 ...로 옮김`)나 `identity-events:preference-service:dead` 스트림의 `error`, `eventId`를 확인한다.
2. 원인을 고친다. 잘못된 내용으로 발행된 이벤트는 같은 내용으로 재발행해도 다시 격리되므로 Identity에서 바로잡는다.
3. Identity 담당자가 `EventOutbox.requeue(eventId)`나 [재발행 SQL](../common-event/README.md#4-재발행)로 다시 보낸다. 격리된 이벤트는 inbox에 없으므로 그대로 처리된다.
4. `privacy_operation.state`와 Identity `withdrawal_ack`의 preference-service 행을 확인한다.

재시도를 모두 쓴 `FAILED`는 원인을 고친 뒤 Identity에서 `withdrawal_ack`의 `retry_count`를 0, `next_retry_at`을 현재로 바꾸면 다시 시작한다.

## 접근 차단

`BLOCKED`와 `LOCAL_DONE`을 똑같이 차단한다. 모든 쓰기 API는 과거 성공 기록보다 차단을 먼저 확인하므로 이미 성공한 명령을 다시 보내도 이전 응답을 받을 수 없다. 응답 코드는 기존 API 계약을 유지했다.

| 대상 | 응답 |
|---|---|
| 온보딩 제출, 스와이프, 찜, 내 조미료, 홈 | 401 UNAUTHORIZED |
| 프로필 조회·수정, 내부 온보딩 상태·알레르기 조회 | 404 USER_NOT_FOUND |
| 취향 초기화 | 403 ACCOUNT_BLOCKED |
| AI 취향 정보(내부) | 404 ACCOUNT_NOT_AVAILABLE |

- 온보딩 선택지, 알레르기 사전, 조미료 사전 검색은 막지 않는다. 사용자 데이터가 없는 공용 사전이다.
- 차단이 커밋되기 전에 읽기를 시작한 요청은 그 시점의 응답으로 끝날 수 있다.
- EVT-001이 도착하기 전까지는 만료되지 않은 access token으로 접근할 수 있다.

## DONE의 범위와 보존 정책

| 구분 | 현재 상태 |
|---|---|
| 접근 차단 | `BLOCKED` 커밋 시점부터 |
| 삭제 상태 전환 | `LOCAL_DONE`. **접근 차단 상태로 바꾸는 일이 끝났다는 뜻이며, 데이터 삭제 완료가 아니다** |
| 보존 범위 | 온보딩, 제약, 찜, 조미료, 스와이프, 집계, 안내 이력, 명령 기록, outbox·inbox를 모두 그대로 보관 |
| 보존 기간 | **미정** |
| 최종 파기 | **미정.** 파기 대상, 방법(삭제·익명화), 실행 주체, 완료 통지 방법을 정해야 하며 파기 작업은 구현하지 않았다 |

알레르기와 직접 입력 원문이 보관 대상에 포함되므로 보존 기간과 파기 기준을 정해야 한다. 기준이 정해지면 `completed_at`을 기산점으로 쓸 수 있다.

재가입한 사용자는 새 userId를 쓰므로 이전 온보딩, 취향, 찜과 최초 안내 이력(PREF-028)을 이어받지 않는다. 이전 userId의 차단은 계속 유지된다.

## 테스트 설정

`src/test/resources/config/application.yml`이 테스트의 `events.enabled` 기본값만 `false`로 덮어쓴다. `src/test/resources/application.yml`에 두면 운영 설정 전체를 가리므로 이 경로를 쓴다. 이벤트를 쓰는 테스트는 `events.enabled=true`를 직접 지정한다. `EventConfigurationTest`가 운영 설정이 그대로 읽히는지 확인한다.

## 검증

2026-12-29, Java 17, Docker 사용.

- `./gradlew build --max-workers=2` 성공. XML 기준 Java 전체 1,210건에서 실패·오류·생략 0건.
- 이후 스와이프 경합 시험 10건을 추가하고 `./gradlew :preference-service:build`를 다시 실행했다. preference-service 251건에서 실패·오류·생략 0건이며, 이 작업에서 추가한 것은 `WithdrawalPostgresTest` 53건과 `EventConfigurationTest` 2건이다. 이때 다른 모듈은 다시 실행하지 않았다.
- 첫 전체 빌드에서는 Identity `WithdrawalResultTest.simultaneousRetriesRunOnce` 5건이 실패했고, 다시 실행해 통과했다. 테스트가 DB 시각과 JVM 시각을 비교하는데 당시 Docker 시계가 호스트보다 약 0.8초 빨랐던 것이 원인으로 보인다. Identity 코드는 바꾸지 않았다.
- `WithdrawalPostgresTest`는 PostgreSQL 18과 Valkey 8.1 컨테이너를 쓰지만 **Identity 메시지는 같은 형식으로 흉내 낸 것이다.** 격리, 차단, 원자성, 재시도, 중복, Reset·찜·재구축·첫 온보딩과의 동시 처리를 확인한다.
- **스와이프와 탈퇴의 경합**: 실제 스와이프 API로 첫 행동을 저장한 뒤, 두 번째 스와이프와 탈퇴를 겨루게 한다. 사용자 행의 잠금 대기 순서를 고정해 양쪽 선점을 모두 확인하고, 순서를 정하지 않은 동시 실행도 8회 반복한다.
  - 스와이프가 먼저면 200이고, 첫 행동 확정·순번·좋아요 수·집계까지 저장된 뒤 탈퇴가 끝난다.
  - 탈퇴가 먼저면 401이고, 스와이프 원장·슬롯·세션·집계·명령 기록이 경합 전과 같다.
  - 두 경우 모두 이전에 성공한 명령, 경합한 명령, 새 명령을 다시 보내면 401이며 데이터와 `LOCAL_DONE`이 바뀌지 않는다.
- **실제 Identity 연동**: 격리한 컨테이너에 두 서비스의 실행 jar를 띄우고 Identity 탈퇴 API를 호출했다. 정상 탈퇴, 데이터 없는 사용자, `FAILED` 후 Identity의 자동 재전송, preference-service가 꺼진 동안의 탈퇴 후 재기동에서 모두 `withdrawal_ack`가 `DONE`이 됐다. 재전송은 `next_retry_at`을 앞당겨 확인했다. Gateway와 Google 로그인을 통한 재가입은 이 확인에 포함하지 않았고, 재가입은 새 userId로 시험했다.

## 남은 일

- 보존 기간과 최종 파기 기준 결정 및 구현
- EVT-003 이름 정리와 발행. 그전까지 미발행 행이 계속 쌓이며, 발행 대기 인덱스가 없어 outbox 조회가 전체 행을 훑는다. common-event 5절이 권장하는 인덱스는 스키마 변경이 필요해 이번 범위에서 제외했다.
- 격리된 탈퇴 이벤트의 알림. 지금은 ERROR 로그로만 알 수 있다.
- 배포 환경에서의 송수신 확인
