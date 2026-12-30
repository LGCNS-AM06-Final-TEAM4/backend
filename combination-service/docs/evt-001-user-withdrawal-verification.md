# EVT-001 회원 탈퇴 구독, 동시성 경합 차단 및 EVT-007 계약 검증 (WBS 3.4.4)

- 기준 브랜치: `origin/develop` (`6759ba6d0707ca5b5128b4ad75668e9b8edd5aa9`, PR #374 `[3.4.2]` · PR #372 · PR #378 머지 포함)
- 작업 브랜치: `feat/3.4.4-evt001-user-withdrawal-cleanup`
- 연결 이슈: `#375`
- 검증 일시: 2026-12-30

---

## 1. 서비스 간 계약 대조표 (`EVT-001` / `EVT-007`)

`identity-service` (`WithdrawalService.java`, `WithdrawalResultService.java`, `WithdrawalRetryService.java`, `WithdrawalConfig.java`, `application.yml`), `preference-service` (PR #363 `WithdrawalService.java`, `WithdrawalRepository.java`, `UserWithdrawnEvent.java`, `WithdrawalPostgresTest.java`, `application.yml`), `order-service` (`UserWithdrawnHandler.java`, `WithdrawnUserInterceptor.java`, `WithdrawalRepository.java`, `OutboxRepository.java`), `community-service` (`EventSubscriberConfig.java`), `common-event/README.md` 2·3·4·6절을 코드 기준으로 정밀 대조했습니다.

### 1-1. `EVT-001` (회원 탈퇴 수신 계약)

| 항목 | `identity-service` / `common-event` 계약 | `combination-service` 구현 |
|---|---|---|
| Stream 키 | `identity-events` | `settings.event_withdrawal_stream` (`identity-events`) |
| `eventType` | `UserWithdrawn` | `settings.event_withdrawal_event_type` (`UserWithdrawn`) |
| Consumer Group / Name | 서비스명 고정 (`combination-service`) | `settings.event_consumer_group` (`combination-service`), consumer = group |
| 동일 스트림 무시 이벤트 | `ProfileChanged` (EVT-004, `common-event/README.md` 5절) | `settings.event_withdrawal_ignored_types` (`ProfileChanged`) 즉시 ACK |
| 격리 스트림 | `{stream}:{group}:dead` (`maxlen=1000`) | `identity-events:combination-service:dead` (`maxlen=1000`, `approximate=True`) |
| Inbox 키 | `(consumer_name, event_id)` | `consumer_name="combination-service.EVT-001"`, `source_service="identity-service"` |
| 8필드 Envelope | `eventId`, `eventType`, `aggregateType="User"`, `aggregateId=userId`, `aggregateRevision`, `schemaVersion="1"`, `occurredAt`, `payload` | `parse_event_envelope()`에서 8필드 길이·정수·타임존 엄격 검증 |
| Payload 스키마 | `{"requestId", "userId", "withdrawnAt", "lifecycleKey"}` (`lifecycleKey == userId == aggregateId`) | `parse_user_withdrawn_payload()`에서 중복 JSON 키, 식별자 형식, `userId == aggregateId == lifecycleKey`, ISO-8601 타임존 검증 |
| 결합 불일치 방어 | 기존 `requestId`/`userId`/`lifecycleKey`와 상충 시 `InvalidEventException` 격리 (`preference` / `order` 일치) | Tx-1에서 `withdrawn_user` 대조 후 상충 시 `InvalidEventError` → `:dead` 격리 + 기존 기록·타 사용자 무영향 |

### 1-2. `EVT-007` (탈퇴 처리 결과 발행 계약 — 2단계 트랜잭션 + `DONE`/`FAILED` + `requeueLatest`)

`identity-service` `WithdrawalResultService.java` L33-34 `PARTICIPANTS`에 `"combination-service"`가 포함되어 있으며, `preference-service`(PR #363) 및 `order-service`와 동일한 2단계 트랜잭션 및 결과 계약을 적용했습니다.

| 항목 | `identity-service` / `preference-service`(PR #363) / `order-service` 계약 | `combination-service` 구현 |
|---|---|---|
| Stream 키 | `withdrawal-results` | `settings.event_withdrawal_result_stream` (`withdrawal-results`) |
| `eventType` | `WithdrawalProcessed` | `RESULT_EVENT_TYPE = "WithdrawalProcessed"` |
| `aggregateType` | `"withdrawal_request"` | `RESULT_AGGREGATE_TYPE = "withdrawal_request"` |
| `aggregateId` | `requestId` (EVT-001 payload `requestId`) | `payload.request_id` |
| `aggregateRevision` | `DONE` → `2`, `FAILED` → `1` | `RESULT_DONE_REVISION = 2`, `RESULT_FAILED_REVISION = 1` |
| `schemaVersion` | `"evt-007.v1"` | `RESULT_SCHEMA_VERSION = "evt-007.v1"` |
| `sourceService` (identity inbox 기록) | `payload.serviceName` (`"combination-service"`) | `RESULT_SERVICE_NAME = "combination-service"` |
| Payload 필드 | `requestId`, `serviceName`, `status` (`DONE`\|`FAILED`), `errorCode` (`null` 또는 `[A-Za-z0-9_.-]{1,100}`), `processedAt` (UTC `Z`) | 정확히 5필드 일치 (`errorCode`: `None` \| `DATA_INTEGRITY_ERROR` \| `WITHDRAWAL_PROCESS_FAILED`) |
| Tx-1 (차단 영속화) | 삭제 전 `withdrawn_user(status='BLOCKED')` 먼저 커밋하여 후속/동시 접근 즉시 차단 | `_block_user()`에서 배타 락 획득 후 `BLOCKED` 선커밋 |
| Tx-2 (삭제 + `DONE` + `EVT-007`) | 10개 테이블 삭제 + `withdrawn_user='DONE'` + `inbox_event` + `EVT-007(DONE, rev=2)` 단일 트랜잭션 커밋 | `_cleanup_and_complete()`에서 원자 커밋 |
| Tx-2 인프라 장애 | `BLOCKED` 유지, `FAILED` 미발행, `inbox_event` 미기록, 소비기 pending 무한 재시도 후 복구 | `is_outage_error()`(`OperationalError`, `RedisError`, SQLSTATE `08/40/53/57/58/55P03`) 예외 전파; 소비기 `_record_failure_attempt()`는 비장애 실패만 `in_memory`로 집계해 장애 누적 `XPENDING times_delivered`로 인한 조기 `:dead` 격리 방지 |
| Tx-2 비장애 처리 실패 (Tx-3) | Tx-2 전체 롤백, `BLOCKED` 유지한 채 `status='FAILED'` + `EVT-007(FAILED, rev=1, errorCode)` 기록, `inbox_event` 미기록 → `identity` 재시도 시 동일 `eventId`로 `DONE` 완료 | `_record_failure()` (`DATA_INTEGRITY_ERROR` / `WITHDRAWAL_PROCESS_FAILED`), `DONE`은 절대 `FAILED`로 되돌리지 않음 |
| 이미 `DONE` 재수신 멱등성 | 재삭제 없음, `completed_at` 유지, 기존 `EVT-007(DONE)` outbox 행을 동일 `event_id`로 `requeueLatest` (`published_at=NULL, attempt_count=0`) | `requeue_latest_outbox()`로 중복 outbox 행 생성 없이 동일 `event_id` 재전송 |

---

## 2. 탈퇴 중 HTTP / 백그라운드 워커 데이터 재생성 경합 3건 보완

### 핵심 메커니즘 (`combination.withdrawn_user` + Reader-Writer Per-User Lock)
- **영구 Tombstone (`combination.withdrawn_user`)**: `014_withdrawal_inbox.sql`에 `CREATE TABLE IF NOT EXISTS`로 멱등 추가(`013_product_snapshot_inbox.sql` 직후 적용 검증 완료). `BLOCKED`/`DONE`/`FAILED` 어느 상태든 해당 `user_id` 행이 존재하면 모든 사용자 API를 **`401 UNAUTHORIZED`**(`order-service` `WithdrawnUserInterceptor` 및 `preference-service` PR #363과 동일)로 차단하고, 백그라운드 워커 결과는 재생성 없이 안전 폐기합니다.
- **Reader-Writer Per-User Lock (`app/services/withdrawal_guard.py`)**:
  - 일반 HTTP·워커 쓰기 트랜잭션: **공유 락**(`pg_advisory_xact_lock_shared` / SQLite `_RWLock.acquire_shared`)을 획득하여 **동일 활성 사용자의 서로 다른 키 병렬 요청을 블로킹하지 않음**.
  - `EVT-001` 탈퇴 처리(Tx-1·Tx-2·Tx-3): **배타 락**(`pg_advisory_xact_lock` / SQLite `_RWLock.acquire_exclusive`)으로 진행 중 쓰기 트랜잭션과 직렬화.
  - 락 계층: `command_lock(user, key)` → `user_withdrawal_lock(user)` → 테이블 행 락 순서로 교착 방지.

### 경합 3건별 점검·보완 내역
1. **경합 1 — 탈퇴 중 이미 진입한 HTTP 요청의 INSERT/UPDATE 재생성**: `shopping.py` (`create`, `patch`), `event_cards.py` (`generate`), `combination_editor.py` (`save_edit`, `save_combination`), `combination_generation.py` (`generate_completed_combination`) 커밋 직전 shared 락 + 탈퇴 재확인으로 `401 UNAUTHORIZED` 차단 및 0행 재생성.
2. **경합 2 — 탈퇴 직전 큐에 들어간 백그라운드 워커/잡의 결과 재생성**: `JobRepository.claim` 탈퇴 잡 클레임 차단(`CANCELED` 스킵), `JobRepository.complete`/`renew`/`fail` shared 락 + 탈퇴 확인 시 `False` 반환(0행 기록), `EventRuntime.execute` 및 `ImageWork.set_cards` 안전 폐기(`ai_event_card_run` 0행).
3. **경합 3 — 탈퇴 완료 후 동일 사용자의 후속 HTTP 요청 차단**: 사용자 API 17개 엔드포인트 전수 `401 UNAUTHORIZED`, 내부 `GET /internal/v1/combinations/{id}/snapshot`은 `BLOCKED`/`FAILED` 잔존 행 포함 `404 COMBINATION_NOT_FOUND`, `event_publisher.py`는 배치 로드 후 `XADD` 직전 DB 최신 상태(행 잔존·미발행·비-`EVT-007` 소유자 탈퇴 여부)를 재확인해 삭제/탈퇴 건을 건너뛰고 `EVT-007`만 정상 발행, 타 활성·신규 재가입 `userId` 정상 동작 확인.

---

## 3. `combination` 스키마 테이블 전수 분류 (17개, `001`~`014`)

### 3-1. 삭제 대상 테이블 (10개, 단일 트랜잭션·FK 안전 자식→부모 순서)

| 순서 | 테이블 | ORM 모델 | 사용자 식별 / 연계 기준 | FK / 삭제 주의사항 |
|---:|---|---|---|---|
| 1 | `ai_event_card_run` | `CardRun` | `owner = userId` OR `request_id IN (user shopping ids)` | `FK -> ai_shopping_request(id) ON DELETE CASCADE` |
| 2 | `ai_shopping_command_claim` | `CommandClaim` | `owner = userId` OR `request_id IN (user shopping ids)` | `FK -> ai_shopping_request(id) ON DELETE CASCADE` |
| 3 | `ai_shopping_command` | `Command` | `owner = userId` OR `request_id IN (user shopping ids)` | `FK -> ai_shopping_request(id) ON DELETE CASCADE` |
| 4 | `ai_shopping_request` | `Shopping` | `owner = userId` | 부모 요청 테이블 |
| 5 | `calculated_combination` | `CalculatedCombination` | `owner_id = userId` OR `job_id IN (user job ids)` | **`FK -> ai_generation_job(id)` (NO CASCADE)** — 반드시 6번 선행 삭제 |
| 6 | `ai_generation_job` | `GenerationJob` | `owner_id = userId` | 5번 삭제 완료 후 삭제 |
| 7 | `combination_save_command` | `CombinationSaveCommand` | `owner = userId` OR `combination_id IN (user combo ids)` | 저장 멱등 명령 이력 |
| 8 | `combination_generation_command` | `CombinationGenerationCommand` | `payload->>'owner' = userId` OR `id IN (user combo ids)` | 내부 생성 명령 스냅샷 |
| 9 | `combination_detail` | `Combination` | `owner = userId` | 조합 상세·품목·슬라이더·리뷰 스냅샷 |
| 10 | `outbox_event` (미발행 사용자 건) | `CombinationOutbox` | `published_at IS NULL AND event_type <> 'WithdrawalProcessed' AND (payload->>'userId' = userId OR aggregate_id IN (user combo ids))` | 미발행 `CombinationSaveRequested`만 삭제; 기발행 행 및 `WithdrawalProcessed` 보존 |

### 3-2. 보존 대상 테이블 (7개)

| 테이블 | 보존 근거 |
|---|---|
| `ai_call_log` | 운영 LLM 토큰·지연·비용 지표(`owner`/PII 없음) |
| `ai_card_image` | 레시피/장면/테마 기준 공유 이미지 캐시 |
| `ai_card_image_claim` | 이미지 생성 동시성 단기 락(`owner`는 작업 락 토큰) |
| `ai_image_usage` | 이미지 생성 서버 일일 한도 카운터 |
| `product_snapshot` | `EVT-006` 카탈로그 상품 로컬 스냅샷(공유 마스터, PR #374) |
| `inbox_event` | 이벤트 중복 차단 원장 (`app/models/inbox_event.py` 단일 정본, `EVT-006` / `EVT-001` 공용) |
| `withdrawn_user` | 탈퇴 사용자 영구 차단 Tombstone 및 상태 원장 (`BLOCKED`/`DONE`/`FAILED`) |

---

## 4. 재검증 결과 (`origin/develop` `1e37bf6c` 통합 기준)

- Python 실행 환경: `C:\Users\user\AppData\Roaming\orca\chat-scratch\3fd639619e22da5a62ffc15c6e1a3364\env\Scripts\python.exe`
- 임시 컨테이너 환경: `postgres:18` (`PostgreSQL 18.7`, `127.0.0.1:55432`) + `valkey/valkey:8.1` (`Valkey 8.1.13`, `127.0.0.1:49822` 자동 폴백; 호스트 `56379` Windows 예약 포트 대역 회피)

| 검증 항목 | 결과 | 세부 내용 |
|---|---|---|
| `ruff check` (변경·신규·통합 Python 22개 파일) | PASS (0건) | `All checks passed!` |
| `git diff --check` / `--cached --check` | PASS (0건) | 공백·충돌 마커 없음 |
| `migrations/apply.psql` 2회 연속 멱등 적용 (`001`~`014`) | PASS (`rc=0, rc=0`) | 1차 17개 테이블 생성(`013_product_snapshot_inbox.sql` + `014_withdrawal_inbox.sql` `IF NOT EXISTS` 멱등 확인), 2차 무오류 통과 |
| `tests/test_evt001_user_withdrawal.py` | PASS (`39 passed`, 0 skipped) | 단위/SQLite 34건 + PG 18.7·Valkey 8.1.13 실통합 5건 |
| `tests/test_evt006_product_snapshot.py` | PASS (`31 passed`, 0 skipped) | 단위/SQLite 27건 + PG 18.7·Valkey 8.1.13 실통합 4건 (`InboxEvent` 단일화·lifespan 병렬 기동 회귀 확인) |
| `tests/test_config.py` + `tests/test_api_access.py` + `tests/test_confirmation.py` | PASS (`55 passed`, 0 skipped) | 설정·인증·동일 사용자 병렬 키 처리 회귀 확인 |
| `tests/test_generation_postgres.py` | PASS (`41 passed`, 0 skipped) | `013`+`014` 포함 PG 18.7 동시성·락 회귀 확인 |
| **합계** | **166 passed, 0 failed, 0 skipped** | 전수 통과 |
| 임시 컨테이너 및 Docker 정리 | PASS | `evt001-pg-tmp`, `evt001-valkey-tmp` 삭제(`leftover_evt001_containers=[]`), `docker desktop stop` 정상 종료 (`rc=0`) |
| PR #376 리뷰 수정 대상 검증 (Docker 미기동) | PASS (`63 passed, 9 skipped`) | `ruff check` 0건, `git diff --check` 0건, `test_evt001_user_withdrawal.py`(35 passed, 5 skipped) + `test_evt006_product_snapshot.py`(28 passed, 4 skipped) — 장애 6회 후 비장애 오류 1회 미격리·복구 및 5회 지속 실패 `:dead` 격리 회귀 통과 |
| PR #376 `DFRAKE` 리뷰 2건 + `develop`(`6759ba6d`) 병합 대상 검증 (Docker 미기동) | PASS (`253 passed, 9 skipped`) | `ruff check` 0건, `git diff --check` 0건, `test_evt001_user_withdrawal.py`(38 passed, 5 skipped), `test_evt006_product_snapshot.py`(28 passed, 4 skipped), `test_combination_save_snapshot.py`, `test_combination_generation.py`, `test_personalized_sides.py`, `test_config.py`, `test_api_access.py`, `test_event_publisher.py` 전수 통과 |

---

## 5. 미확인 실환경 구간 (명시)

- **실제 `identity-service` 컨테이너 ↔ `combination-service` 컨테이너 멀티-서비스 Compose 실왕복**: 코드 계약(`WithdrawalService.java`, `WithdrawalResultService.java`, `WithdrawalRetryService.java`)과 100% 일치하는 Envelope·Payload로 PG 18.7 + Valkey 8.1.13 실통합 검증을 완료했으나, `identity-service` Spring Boot 프로세스를 함께 띄워 `WithdrawalTask.status == COMPLETED` 전환까지 확인하는 멀티-서비스 Docker Compose 왕복은 수행하지 않았습니다.
- **AWS ElastiCache Valkey TLS(`REDIS_SSL=true`) + RDS PostgreSQL 운영 환경**: 로컬 Docker 평문 Valkey 8.1.13 / PostgreSQL 18.7에서 검증했으며, 운영 AWS 네트워크·TLS 환경 기동은 배포 후 확인이 필요합니다.
