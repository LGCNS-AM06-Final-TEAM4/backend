# common-event

Redis Streams로 이벤트를 주고받는 공통 모듈이에요. outbox 발행, 구독, 중복 방지(inbox), 격리, 길이 제한, 재발행을 맡아요.
Redis와 JDBC가 딸려 오기 때문에 `common`과 나눴어요. 이벤트를 쓰는 서비스만 의존하고, gateway는 의존하지 않아요.

## 1. 쓰는 법

```groovy
implementation project(':common-event')
```

```yaml
events:
  group: order-service                # 구독이 있으면 필수
  outbox:
    streams:                          # 여기 적은 eventType만 발행
      SampleCreated: sample-events
  sample-changed:                     # 구독할 이름은 서비스가 정한 키로 받는다
    stream: other-events
    event-type: SampleChanged
```

스트림, 이벤트, 그룹 이름은 팀이 정하기 전이라 모듈에 기본값이 없어요. 위 이름은 예시예요.

**발행**: 업무 데이터와 같은 트랜잭션에서 남기면, 커밋된 뒤 발행 스레드가 보내요. 트랜잭션 밖에서 부르면 예외가 나요.

```java
outbox.append(eventType, "sample", sampleId, version, "sample.v1", occurredAt, payload);
```

**구독**: 빈을 등록하면 돼요. inbox 기록과 handler가 한 트랜잭션이라, handler는 업무 처리만 하면 돼요.

```java
@Bean
EventSubscription sampleChanged(@Value("${events.sample-changed.stream}") String stream,
                                @Value("${events.sample-changed.event-type}") String eventType,
                                SampleChangedService service) {
    return EventSubscription.of(stream, eventType, "order-service.EVT-000", "sample-service", service::apply);
}
```

- `consumerName`(위의 `order-service.EVT-000`)은 inbox의 키예요. 바꾸면 이미 처리한 이벤트를 다시 처리해요.
- 트랜잭션을 나눠 커밋해야 하면(예: 탈퇴 차단 먼저) `EventSubscription.selfManaged`를 쓰고, 마지막 트랜잭션에서 `inbox.markProcessed`를 불러요.
- **순서는 완전히 보장되지 않아요.** 재발행하거나 태스크가 둘일 때 옛 이벤트가 나중에 올 수 있어요. handler는 `aggregateRevision`이나 업무 버전을 비교해 옛것을 무시해야 해요(`inbox.maxRevision` 사용 가능).

### 설정값

| 키 | 기본값 | 뜻 |
|---|---|---|
| `events.enabled` | `true` | `false`면 발행 · 구독 스레드를 띄우지 않음. outbox 기록은 됨 |
| `events.group` | 없음 | consumer group |
| `events.retry-delay` | `3s` | 장애 때 재시도 간격 |
| `events.max-attempts` | `5` | 장애가 아닌 처리 실패를 몇 번 시도하고 격리할지 |
| `events.max-len` | `10000` | 발행 스트림 길이 제한 (`XADD MAXLEN ~`) |
| `events.max-len-by-stream.<스트림>` | 없음 | 스트림별로 덮어쓸 값 |
| `events.dead-max-len` | `1000` | 격리 스트림 길이 제한 |
| `events.dead-stream` | `{stream}:{group}:dead` | 격리 스트림 이름 규칙 |
| `events.outbox.enabled` | `true` | `false`면 발행 스레드만 끔 |
| `events.outbox.poll-delay` | `1s` | 보낼 것이 없을 때 확인 간격 |
| `events.outbox.batch-size` | `50` | 한 번에 꺼낼 건수 |
| `events.outbox.max-attempts` | `10` | 이벤트 자체 문제로 발행에 실패할 때 멈추는 횟수 |

길이 제한은 스트림 10,000, 격리 스트림 1,000으로 정했어요(12/22). 모든 서비스가 기본값을 그대로 써요. `spring.data.redis.timeout`은 1초보다 길어야 해요(현재 2초).

## 2. 공통 봉투 (Python combination도 같은 형식)

`XADD`의 필드이고, 값은 모두 문자열이에요. 8개 모두 필수이고, 하나라도 없거나 형식이 틀리면 받는 쪽이 바로 격리해요.

| 필드 | 형식 | 최대 길이 | 뜻 |
|---|---|---|---|
| `eventId` | UUID | 64 | 이벤트 ID. 재발행해도 같음. 받는 쪽이 중복을 거르는 키 |
| `eventType` | 문자열 | 100 | 이벤트 종류 |
| `aggregateType` | 문자열 | 60 | 대상 종류 |
| `aggregateId` | 문자열 | 64 | 대상 ID |
| `aggregateRevision` | 정수 | - | 대상의 버전. 같은 대상에서 커지기만 함 |
| `schemaVersion` | 문자열 | 30 | payload 형식 버전 |
| `occurredAt` | ISO-8601 UTC, `Z`로 끝남 | - | 일어난 시각. 받을 때는 `+09:00`도 읽음 |
| `payload` | JSON 객체 문자열 | - | 이벤트별 내용 |

payload 규칙 (`outbox.append`가 확인하고, 어기면 예외):

- 개인정보를 넣지 않아요. `userId`까지만 돼요. 이름에 `email`, `nickname`, `phone`, `contact`가 들어간 필드를 막아요.
- EVT-004(프로필 변경)도 `nickname` 없이 `userId`와 `changedAt`만 보내요(12/22 결정). community는 이벤트를 받으면 API-ID-I01로 닉네임을 조회해요.
- `At`으로 끝나는 시각은 `Z`로 끝나야 해요.

Python에서 보낼 때(redis-py). `outbox_event` 행을 읽어 보내고, 성공하면 `published_at`을 채워요.

```python
r.xadd(stream, {
    "eventId": row.event_id, "eventType": row.event_type,
    "aggregateType": row.aggregate_type, "aggregateId": row.aggregate_id,
    "aggregateRevision": str(row.aggregate_revision), "schemaVersion": row.schema_version,
    "occurredAt": row.occurred_at.astimezone(timezone.utc).isoformat().replace("+00:00", "Z"),
    "payload": json.dumps(row.payload, ensure_ascii=False),
}, maxlen=max_len, approximate=True)
```

## 3. 실패했을 때

| 상황 | 동작 |
|---|---|
| DB · Redis 장애 | 풀릴 때까지 재시도. 횟수를 세지 않고, 뒤 이벤트가 앞지르지 않음 |
| 봉투 · JSON 오류, `InvalidEventException`, 제약 조건 위반(중복 키 제외) | 바로 격리 |
| 그 밖의 예외 | `max-attempts`번 시도한 뒤 격리 |
| 처리 중 종료 | ACK하지 않음. 새 태스크가 바로 이어받음 |
| ACK 전에 길이 제한으로 잘림 | WARN 로그에 `streamId`, 그 뒤 ACK |
| 읽기도 전에 잘림 | WARN 로그에 잘린 건수와 앞뒤 `streamId` |
| 구독하지 않는 `eventType` | 건너뛰고 ACK. 종류마다 INFO 한 번 |

- 격리된 이벤트는 원래 필드에 `originalId`와 `error`가 붙어요. `error`에는 오류 종류와 위치만 남기고, 행의 값이 섞일 수 있는 원래 메시지는 남기지 않아요. `InvalidEventException`의 메시지는 그대로 남으니 개인정보를 넣지 않아요. inbox에는 남지 않으므로, 원인을 고치고 재발행하면 처리돼요.
- 잘린 이벤트의 본문과 `eventId`는 Redis에 남아 있지 않아요. `streamId` 앞부분이 발행 시각(ms)이라 이걸로 구간을 찾아요.
- 확인과 읽기 사이의 아주 짧은 틈에 잘린 것은 로그가 빠질 수 있어요.

## 4. 재발행

공개 API는 없어요. 발행 서비스의 코드에서 `EventOutbox`를 부르거나, 그 서비스 스키마에 아래 SQL을 실행해요. 같은 `eventId`로 다시 나가고, 받는 쪽은 빠진 것만 처리해요.

| 경우 | 메서드 |
|---|---|
| `eventId`를 알 때 | `requeue(eventIds)` |
| 잘린 구간만 알 때 | `requeuePublishedBetween(eventType, from, to, limit)`을 0이 나올 때까지 반복. `to`가 미래면 예외 |
| 한 대상의 마지막 결과를 다시 보낼 때 (예: EVT-007) | `requeueLatest(eventType, aggregateId)` |

```sql
-- from · to: 로그의 앞뒤 streamId를 시각으로 바꾸고 1분쯤 여유를 둔다. 예: to_timestamp(1797921474828 / 1000.0)
-- to는 반드시 이미 지난 시각이어야 한다. 미래면 방금 다시 보낸 이벤트가 또 걸려 끝없이 되풀이된다
UPDATE outbox_event SET published_at = NULL, attempt_count = 0
 WHERE event_id IN (SELECT event_id FROM outbox_event
                     WHERE event_type = :eventType AND published_at BETWEEN :from AND :to
                     ORDER BY published_at, event_id LIMIT 1000);
```

1. 구독 서비스가 정상인지 먼저 확인해요.
2. 한 번에 길이 제한보다 적게 되돌리고, 구독 쪽이 다 처리한 뒤 다음 묶음을 해요. 한꺼번에 되돌리면 다시 잘려요.

`attempt_count`는 "마지막으로 발행 대기가 된 뒤 시도한 횟수"예요. 발행 성공과 이벤트 자체 문제는 1씩 늘리고, 장애는 세지 않고, 재발행을 요청하면 0으로 돌려요. `events.outbox.max-attempts`에 닿으면 ERROR 로그를 남기고 멈추며, `requeue`로 다시 시작해요.

재발행하려면 발행이 끝난 outbox 행도 남아 있어야 해요. 지우는 기준은 아직 없어요(6절).

## 5. 기존 코드와 다른 점, 전환 방법

기준: community는 develop `7cbc59b`, order는 PR #42 `b32753f`예요.

| 항목 | community | order #42 | common-event | 이유 |
|---|---|---|---|---|
| consumer 이름 | 그룹 이름으로 고정 | hostname + 1분 뒤 claim | 그룹 이름으로 고정 | 새 태스크가 바로 이어받고, 옛 consumer가 쌓이지 않음 |
| 한 스트림에 여러 이벤트 | 구독마다 1종류 | 구독마다 1종류 | 스트림마다 스레드 하나가 나눠 줌 | 같은 그룹으로 구독을 둘 띄우면 서로의 이벤트를 ACK해 잃음 |
| inbox 기록 | handler | handler | 모듈 (직접 관리도 가능) | 빠뜨릴 수 없게 |
| 봉투 검증 | 4개 필드 | payload만 | 8개 모두 | 잘못된 발행을 바로 찾음 |
| 제약 조건 위반 | 바로 격리 | 5번 뒤 격리 | 바로 격리, 중복 키만 재시도 | 중복 키는 동시 요청 때문일 수 있음 |
| Redis 명령 오류 | 5번 뒤 격리 | 재시도 | 재시도 | 장애 조치 중의 오류로 이벤트를 버리지 않음 |
| 커밋 실패(그 밖의 트랜잭션 오류) | 계속 재시도 | 계속 재시도 | 정한 횟수 뒤 격리 | 고칠 수 없는 이벤트가 스트림을 막지 않게 |
| 잘린 이벤트 로그 | 없음 | 일부만 (아래 표) | ACK 전 + 읽기 전 | 읽기 전에 잘린 것은 pending에도 남지 않음 |
| 길이 제한 (발행 / 격리) | 없음 | 100,000 / 10,000 | 10,000 / 1,000 | 12/22 결정. order는 모듈로 전환할 때 맞춤 |
| 격리 스트림 | `{stream}:{group}:dead` | `{stream}:dead` | `{stream}:{group}:dead` | 어느 서비스가 실패했는지 구분. 팀 결정 필요 |
| 발행 스레드 | - | `@Scheduled` | 전용 스레드 | 다른 예약 작업과 스레드를 나눠 쓰지 않음 |
| 재발행 | - | 일부만 (아래 표) | `eventId`, 발행 시각 구간, 마지막 이벤트 | 유실 로그만 보고 복구할 수 있게 |
| 로그 · 격리 스트림의 오류 내용 | 로그는 전체 스택, `error`는 메시지 | 메시지 | 종류와 위치만 | DB 오류 메시지에 행의 값(닉네임 등)이 들어갈 수 있음. 격리 스트림의 `error`도 같음 |

### order #42와 겹치는 기능

#42가 길이 제한, 유실 로그, 재발행, EVT-007 재전송을 직접 넣어서 모듈과 겹쳐요. EVT-007 재전송은 동작이 같아요.

| 기능 | order #42 | common-event |
|---|---|---|
| 발행 스트림 길이 | `events.outbox.max-len` 하나로 모두 100,000. 피크 50건/초 × 30분을 가정한 값 | `events.max-len` 10,000, `events.max-len-by-stream`으로 스트림별 설정 |
| 격리 스트림 길이 | `events.dead-max-len` 10,000 | 같은 키, 1,000 |
| 길이 제한 끄기 | 0 이하면 끔 | 0 이하면 시작하지 않음 |
| 유실 확인: 받았지만 ACK 전에 잘림 | 본문이 비어 있으면 ERROR 로그. **태스크가 바뀌면(hostname 변경) 로그 없이 사라짐** | 본문이 비어 있으면 WARN 로그. 태스크가 바뀌어도 남음 |
| 유실 확인: 읽기 전에 잘림 | **확인하지 않음** | `XINFO`로 건수와 앞뒤 `streamId`를 남김 |
| 재발행: `eventId`로 | `requeue`. 발행이 끝난 것만 | `requeue`. 시도 횟수를 다 써서 멈춘 것도 됨 |
| 재발행: 구간으로 | 없음. 유실 로그에는 `streamId`만 있어 `eventId`를 따로 찾아야 함 | `requeuePublishedBetween` |
| 재발행: 마지막 결과 | `requeueLatest` | `requeueLatest` |
| `attempt_count` | 성공 +1, 이벤트 자체 문제 +1, 장애는 세지 않음, 재발행하면 0 | 같음. 최대 횟수에 닿으면 ERROR 로그를 남김 |

길이 제한이 100,000에서 10,000으로 줄 때 달라지는 것 (order가 발행하는 EVT-002 · 007을 Valkey 8.1에 넣어 잰 값):

- 메모리: 100,000건이면 두 스트림에 76MB, 10,000건이면 7.6MB. EVT-006처럼 payload가 크면 더 들어요.
- 유실: 구독 쪽이 멈췄을 때 버티는 시간이 10배 차이 나요. 초당 50건이 계속되면 100,000은 약 33분, 10,000은 약 3분이에요(발행률은 #42의 가정).
- 한도를 넘어도 모듈은 유실을 로그로 남겨 재발행할 수 있지만, #42는 로그가 빠질 수 있어 한도가 작으면 더 위험해요.

유실 확인은 두 코드로 같은 시험을 돌려 비교했어요. 받아 놓고 ACK하지 않은 3건과 읽지 않은 197건을 자른 뒤 새 태스크를 띄웠어요. 둘 다 남은 100건은 처리했지만, #42는 로그가 한 줄도 없었고 모듈은 3건의 ID와 "197건"을 남겼어요. #42에서 ACK 전 로그까지 빠진 것은, 옛 hostname의 이벤트를 넘겨받는 `XCLAIM`이 본문 없는 항목을 pending에서 지워 버리기 때문이에요.

### 테이블

`inbox_event`와 `outbox_event`의 컬럼은 다섯 서비스(identity, catalog, preference, order, community)가 모두 같아요. 마이그레이션 없이 바로 쓸 수 있고, 인덱스만 달라요.

| 인덱스 | identity | catalog | preference | order | community |
|---|---|---|---|---|---|
| inbox `(consumer_name, aggregate_id, aggregate_revision DESC)` | 없음 | 없음 | 없음 | 있음 | 있음 |
| outbox 발행 대기 `WHERE published_at IS NULL` | `(occurred_at)` | 없음 | 없음 | `(occurred_at, event_id)` | `(occurred_at)` |

추천: 없는 곳에는 각 서비스가 자기 마이그레이션으로 추가해요. outbox 인덱스는 발행하는 서비스에 필요하고, inbox 인덱스는 `maxRevision`을 쓰는 서비스에만 필요해요. 있는 인덱스를 똑같이 맞출 필요는 없어요.

모듈의 SQL은 스키마를 적지 않아요. 접속 주소의 `currentSchema`(다섯 서비스 모두 설정되어 있음)를 따르므로 자기 스키마만 읽고 써요.

### community

버릴 복사본에서 아래대로 바꿔 community의 기존 테스트가 모두 통과하는 것을 확인했어요.

1. `common-event` 의존성을 추가하고 `EventStreamSubscriber`, `EventEnvelope`, `InboxEventRepository`, `InvalidEventException`을 지워요.
2. `EventSubscriberConfig`는 `EventSubscription` 빈만 만들어요. `consumerName`은 지금 값 `community-service.EVT-006`을 그대로 써요.
3. `ProductChangedService`에서 inbox 기록을 빼요.
4. `ProductChangedEventTest`는 `EventStreamSubscriber` 대신 `@Qualifier("eventWorkers") SmartLifecycle`을 받아요.

설정 키, consumer 이름, 격리 스트림 이름이 지금과 같아 Redis에서 따로 할 일은 없어요.

### order (#42 병합 뒤)

버릴 복사본(develop `7cbc59b` + #42 `b32753f`)에서 아래대로 바꿔 봤어요. `OutboxPublisherTest`를 뺀 기존 테스트 50건이 통과했고, 실제 컨테이너에서 EVT-001 · 005 · 006 처리와 EVT-007 발행 · 재전송이 됐어요. EVT-002 발행은 따로 돌려 보지 않았어요.

| 파일 | 할 일 | 대신 쓰는 것 |
|---|---|---|
| `service/RedisStreamConsumerSupport` | 지움 | 모듈의 구독 스레드 |
| `service/CombinationSavedConsumer`, `ProductChangedConsumer`, `UserWithdrawnConsumer` | 지움 | `EventSubscription` 빈 3개 |
| `service/OutboxPublisher`, `config/OutboxProperties` | 지움 | 모듈의 발행 스레드, `EventProperties` |
| `domain/InvalidEventException` | 지우고 import를 바꿈 | `com.yorijori.common.event.InvalidEventException` |
| `service/OutboxPublisherTest` | 지움 | 모듈의 `EventOutboxTest` |
| `repository/OutboxRepository` | `OutboxRow`, `findPendingIds`, `lockPending`, `markPublished`, `requeue`, `recordAttempt`를 지우고 `insert`는 `EventOutbox.append`를, `requeueLatest`는 같은 이름의 메서드를 부르게 함 | `EventOutbox` |
| `repository/InboxRepository`, 이벤트 handler 3개 | 그대로 둠 | - |

handler가 트랜잭션과 inbox 기록을 이미 직접 하므로, 셋 다 `selfManaged`로 등록하면 handler의 처리 코드는 그대로 써요. `consumerName`은 `order-service.EVT-001`, `EVT-005`, `EVT-006`을 유지해요.

```java
@Bean
EventSubscription userWithdrawn(@Value("${events.user-withdrawn.stream}") String stream,
                                @Value("${events.user-withdrawn.event-type}") String eventType,
                                UserWithdrawnHandler handler, ObjectMapper json) {
    return EventSubscription.selfManaged(stream, eventType, "order-service.EVT-001", "identity-service",
            e -> handler.handle(e.eventId(), json.readValue(e.payload(), UserWithdrawnEvent.class)));
}
```

놓치기 쉬운 것:

- **`InvalidEventException`의 import를 꼭 바꿔요.** order의 것을 그대로 던지면 모듈이 알아보지 못해, 바로 격리하지 않고 5번 다시 시도해요.
- **길이 제한 설정 두 줄을 지워요.** `events.dead-max-len: 10000`은 키가 같아서, 두면 정한 값 1,000 대신 10,000이 돼요. `events.outbox.max-len`은 모듈이 읽지 않으니, 남겨 두면 100,000인 줄 오해하기 쉬워요.

```yaml
events:
  group: order-service              # 구독마다 있던 group을 하나로
  outbox:
    poll-delay: 1s                  # poll-delay-ms: 1000 대신
    streams:                        # 그대로
      OrderPaid: order-events
      WithdrawalProcessed: withdrawal-results
```

- 구독마다 있던 `enabled`는 모듈에 없어요. 모두 끄려면 `events.enabled: false`(테스트 설정도), 하나만 끄려면 그 빈에 `@ConditionalOnProperty`를 붙여요.
- `@EnableScheduling`은 남겨요. `CombinationSavedHandler`가 만료된 임시 저장을 정리할 때 써요.
- 봉투의 8개 필드가 모두 있어야 해요. #42는 `payload`만 확인했으므로, 보내는 쪽이 다 채우는지 먼저 확인해요.
- 격리 스트림이 `{stream}:dead`에서 `{stream}:order-service:dead`로 바뀌어요. 옛 스트림에 남은 이벤트가 있으면 먼저 처리해요.
- #42가 이미 떠 있다면: 옛 태스크를 내리기 전에 `XPENDING`이 0인지 확인해요. hostname으로 받아 둔 이벤트는 새 태스크가 이어받지 못해요. 바꾼 뒤 옛 consumer를 `XGROUP DELCONSUMER`로 지워요.

### identity · catalog · preference · combination

- identity, catalog, preference: 1절대로 붙이고, 필요한 인덱스를 추가해요.
- EVT-004를 받는 community: 조회(API-ID-I01)가 실패하면 모듈은 "그 밖의 예외"로 보고 5번 뒤(기본 설정으로 약 12초) 격리해요. identity가 잠시 멈춘 것 때문에 격리되지 않게, 연결 실패 · 시간 초과 · 5xx는 `TransientDataAccessResourceException`으로 바꿔 던져요. 그러면 장애로 보고 풀릴 때까지 다시 시도해요.
- combination(Python): 이 모듈을 쓸 수 없으니 2절의 형식과 3 · 4절의 규칙(처리 뒤 ACK, inbox, 길이 제한, 같은 `eventId`로 재발행)을 따라 구현해요.

## 6. 정한 것과 정할 것

### 정한 것 (12/22)

| 항목 | 결정 |
|---|---|
| 길이 제한 | 스트림 10,000, 격리 스트림 1,000. order는 모듈로 전환할 때 맞춤 |
| EVT-004 payload | `nickname`을 빼고 `userId`와 `changedAt`만 보냄. community가 API-ID-I01로 조회. 모듈은 `nickname`을 계속 막음 |

### 정할 것: 이름 (TODO(team))

API 명세서에는 번호와 한글 이름만 있고 스트림 · 이벤트 · 격리 스트림 이름이 없어요. 지금 코드의 이름은 임시 값이에요.

| 이벤트 | 지금 코드 (스트림 / 이벤트) | 추천 스트림 | 추천 이벤트 |
|---|---|---|---|
| EVT-001 회원 탈퇴 | order #42: `identity-events` / `UserWithdrawn` | `identity-events` | `UserWithdrawn` |
| EVT-002 모의 결제 완료 | order #42: `order-events` / `OrderPaid` | `order-events` | `OrderPaid` |
| EVT-003 취향 제약 변경 | preference #89: 스트림 없음 / `EVT-003` | `preference-events` | `PreferenceConstraintChanged` |
| EVT-004 프로필 변경 | 없음 | `identity-events` | `UserProfileChanged` |
| EVT-005 조합 저장 요청 | order #42: `combination-events` / `CombinationSaveRequested` | `combination-events` | `CombinationSaveRequested` |
| EVT-006 상품 변경 | order #42 · community: `catalog-events` / `ProductChanged` | `catalog-events` | `ProductChanged` |
| EVT-007 탈퇴 처리 결과 | order #42: `withdrawal-results` / `WithdrawalProcessed` | `withdrawal-results` | `WithdrawalProcessed` |

- 추천 기준: 발행 서비스마다 스트림 하나, 이벤트는 영어 과거형. 지금 코드의 이름을 그대로 살리고, 없는 것만 새로 지었어요.
- EVT-007만 예외예요. 다섯 서비스가 보내고 identity만 받으므로, 스트림을 따로 두면 identity가 하나만 읽으면 돼요.
- 그룹은 지금처럼 서비스 이름(`order-service`, `community-service`)을 추천해요.
- 격리 스트림은 community가 `{stream}:{group}:dead`, order #42가 `{stream}:dead`, 옛 설계가 `<스트림>-dlq`예요. **`{stream}:{group}:dead`를 추천해요.** EVT-006처럼 네 서비스가 받는 이벤트에서 어느 서비스가 실패했는지 이름으로 알 수 있어요.
- 옛 설계의 스트림 4개(`product-interaction-events`, `combination-interaction-events`, `order-completed-events`, `product-stock-events`)는 지금 이벤트 7개와 맞지 않아 쓰지 않는 것을 추천해요.

### 그 밖에 정할 것 (TODO(team))

| 항목 | 지금 상태 | 추천 |
|---|---|---|
| EVT-005 저장 여부의 순서 | 늦게 온 옛 SAVE · UNSAVE를 가릴 기준이 없음 | combination이 저장 상태 순번을 보내기 |
| `occurredAt` 자릿수 | 명세 예시는 초 단위. 모듈은 받은 값 그대로(최대 마이크로초) 보냄 | 그대로 두기 |
| outbox · inbox 보관 기간 | 지우는 작업 없음 | 재발행이 필요할 수 있는 기간보다 길게 |
| 모듈 담당자 | `CODEOWNERS`에 없음 | `/common/`과 같게 |

## 7. 테스트

```bash
./gradlew :common-event:test
```

PostgreSQL 18과 Valkey 8.1 컨테이너를 띄워 확인해요. **Docker가 없으면 컨테이너 테스트는 건너뛰어요.**
