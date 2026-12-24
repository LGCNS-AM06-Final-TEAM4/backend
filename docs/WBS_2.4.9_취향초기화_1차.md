# WBS 2.4.9 1차 · 행동 기반 취향 초기화

[이슈 #210](https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/210) · [공유 API 명세](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit?gid=100) preference-service 11행

## PREF-006 요청과 재시도

본인 프로필 조회(PREF-004) 응답의 `Preference-Epoch`를 확인 화면에 보관하고 `POST /api/v1/preferences/me/reset`에 application/json으로 전송한다. Gateway가 전달한 회원 ID만 사용한다.

```json
{"commandId":"c0f3f74a-3632-4ee3-a1b0-1100bf097dde","expectedEpoch":"0"}
```

성공하면 HTTP 200과 Cache-Control: no-store를 반환한다. 공통 응답의 data 예시는 다음과 같다.

```json
{"epoch":"1","personalizationMode":"OFF","unlock":{"status":"LOCKED","likeCount":0,"target":10}}
```

| 상태 | 클라이언트 처리 |
|---|---|
| 400 VALIDATION_ERROR | UUID와 표준 10진 문자열(0 이상 BIGINT), 필수 필드와 중복 키 확인 |
| 401 UNAUTHORIZED / 403 ACCOUNT_BLOCKED | 인증 또는 탈퇴 차단 확인. 과거 성공 확인도 차단 |
| 409 STALE_EPOCH | 최신 프로필을 조회하고 다시 확인받은 뒤 새 명령으로 요청 |
| 409 COMMAND_IN_PROGRESS / 503 SAVE_RESULT_UNKNOWN / 응답 유실 | 같은 commandId와 expectedEpoch를 유지해 재시도 |
| 422 COMMAND_PAYLOAD_MISMATCH | 이미 사용한 명령 키와 요청 내용 확인 |
| 503 SAVE_FAILED | 롤백된 요청의 실패 원인을 확인하고 재시도 |

동일 명령의 성공 기록은 세대 비교보다 먼저 확인한다. 0→1 요청 후 1→2까지 완료하고 첫 명령을 재전송하면 1을 반환한다. 이때 화면의 최신 세대 2를 되돌리지 않는다. 성공 후 기존 카드, 커서, 안내 토큰과 대기 행동을 폐기하고 최신 상태를 조회한다.

## 트랜잭션과 보존 범위

- 명령별 잠금과 기존 사용자 행 잠금을 사용한다. 소유권, 활성 찜 참조와 현재 확정 순번 범위를 확인한다. 기존 V2 테이블만 사용한다.
- 이전 세션, 슬롯·노출, 추천 결과, 스와이프 원본(대기·안전 접수·취소 포함), SWIPE 제약, 일별 집계·상품별 기여, 이전 체크포인트와 행동 재생 근거를 제거한다. 이전 카드 응답 본문을 비우고 중복 차단용 명령 키·해시·세대·종류를 남긴다.
- 온보딩과 프로필 저장 확인, 알레르기·직접 등록 재료, 보유 조미료·개인 입력, 활성 찜을 보존한다. 찜의 기존 ADD와 해제 재시도에 쓰는 명령·판 참조는 원래 세대로 유지한다. 새 세대의 취향으로 다시 학습하지 않는다.
- 안내 이력의 표시·종료 상태는 유지한다. 자격이 생긴 미표시 첫 해금 모달과 탭 안내는 RESET_SUPPRESSED로 종료한다. 이전 표시 토큰을 무효화하며 홈 사용법 자격은 유지한다.
- 세대, 권위 판, 세션 세대를 각각 1 증가시킨다. 다음 이벤트·변경 순번을 유지하고 직전 확정 상한을 reset_fence에 저장한다. 초기 체크포인트는 format_version=1, 빈 generalDays·priceDays·modalDays와 각 순번 상한을 가진다. 2.4.10에서 재생 코덱과의 호환을 확인한다.
- PREF-I01은 reset_fence 이후의 연속된 확정 순번만 새 세대 집계에 포함한다. 이전 스와이프 제약이 담긴 발행 기록을 정리하고 유효 안전 조건이 달라진 경우 constraint_version을 증가시켜 새 세대 EVT-003을 기존 취향 outbox에 기록한다. 외부 전달 완료는 별도 검증 대상이다.

## 검증과 2차 범위

Java 17과 Docker에서 `./gradlew build`를 실행한다. ResetPostgresTest, SwipePostgresTest, CombinationContextPostgresTest의 XML에서 생략 여부를 확인한다. 테스트는 PostgreSQL 18 Testcontainers와 MockMvc로 진행한다.

1차는 현재 사용자 ID 및 privacy_operation의 기존 차단 기록을 사용한다. Identity의 계정 수명 발급·검증, EVT-001 수신, 탈퇴 삭제 상태와 보존 기간, EVT-007 결과 발행 및 장애 복구·재가입 실연동은 2차 별도 이슈와 PR로 진행한다.
