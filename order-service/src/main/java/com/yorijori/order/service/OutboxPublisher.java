package com.yorijori.order.service;

import com.yorijori.order.config.OutboxProperties;
import com.yorijori.order.repository.OutboxRepository;
import com.yorijori.order.domain.Times;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * outbox_event → Redis Streams 공통 발행기.
 * - events.outbox.streams에 등록된 eventType만 발행한다 (EVT-002 OrderPaid, 추후 EVT-007 등)
 * - 공통 봉투(팀 API 명세서 '서비스 간 연동'):
 *   eventId, eventType, aggregateType, aggregateId, aggregateRevision, schemaVersion, occurredAt, payload
 * - 건당 짧은 트랜잭션(FOR UPDATE SKIP LOCKED)으로 다중 인스턴스 중복 선점을 막고,
 *   Redis·DB 일시 장애 시 다음 주기에 자동 재시도한다.
 * - stream 길이는 events.outbox.max-len으로 제한한다 (XADD MAXLEN ~).
 *   소비자가 오래 밀려 ACK 전 이벤트가 잘렸으면, outbox_event의 같은 행을 OutboxRepository.requeue로
 *   발행 대기로 되돌린다. 이 발행기가 같은 eventId로 다시 보내고, 받는 쪽은 eventId로 중복을 거른다.
 *   운영 예: UPDATE outbox_event SET published_at = NULL, attempt_count = 0 WHERE event_id IN (...)
 */
@Component
@ConditionalOnProperty(name = "events.outbox.enabled", havingValue = "true")
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxRepository outbox;
    private final StreamOperations<String, String, String> streams;
    private final OutboxProperties props;
    private final TransactionTemplate tx;

    private volatile boolean warned;

    public OutboxPublisher(OutboxRepository outbox, StringRedisTemplate redis, OutboxProperties props,
                           TransactionTemplate tx) {
        this.outbox = outbox;
        this.streams = redis.opsForStream();
        this.props = props;
        this.tx = tx;
    }

    @Scheduled(fixedDelayString = "${events.outbox.poll-delay-ms:1000}")
    public void pollAndPublish() {
        publishPending();
    }

    /** 발행 대기 중인 이벤트를 최대 batchSize건까지 발행하고 성공 건수를 돌려준다. */
    public int publishPending() {
        Map<String, String> routes = props.getStreams();
        if (routes.isEmpty()) {
            return 0;
        }
        List<String> ids;
        try {
            ids = outbox.findPendingIds(routes.keySet(), props.getMaxAttempts(), props.getBatchSize());
        } catch (DataAccessResourceFailureException | TransientDataAccessException | RecoverableDataAccessException
                 | TransactionException e) {
            warnOnce("Outbox DB 조회 문제, 다음 주기에 다시 시도: {}", rootMessage(e));
            return 0;
        }
        if (ids.isEmpty()) {
            warned = false;
            return 0;
        }
        int published = 0;
        for (String eventId : ids) {
            try {
                if (publishOne(eventId, routes)) {
                    published++;
                }
                warned = false;
            } catch (RedisConnectionFailureException | RedisSystemException | QueryTimeoutException e) {
                warnOnce("Outbox Redis 발행 문제, 다음 주기에 다시 시도: {}", rootMessage(e));
                break;
            } catch (DataAccessResourceFailureException | TransientDataAccessException | RecoverableDataAccessException
                     | TransactionException e) {
                warnOnce("Outbox DB 문제, 다음 주기에 다시 시도: {}", rootMessage(e));
                break;
            } catch (RuntimeException e) {
                log.error("Outbox 이벤트 발행 실패 (attempt 증가): eventId={}", eventId, e);
                tx.executeWithoutResult(status -> outbox.recordAttempt(eventId));
            }
        }
        return published;
    }

    private boolean publishOne(String eventId, Map<String, String> routes) {
        Boolean done = tx.execute(status -> {
            Optional<OutboxRepository.OutboxRow> locked = outbox.lockPending(eventId);
            if (locked.isEmpty()) {
                return false;
            }
            OutboxRepository.OutboxRow row = locked.get();
            String stream = routes.get(row.eventType());
            if (stream == null || stream.isBlank()) {
                return false;
            }
            Map<String, String> envelope = toEnvelope(row);
            RecordId recordId = streams.add(stream, envelope, addOptions(props.getMaxLen()));
            outbox.markPublished(row.eventId());
            log.info("Outbox 발행 완료: eventType={}, eventId={}, stream={}, streamId={}",
                    row.eventType(), row.eventId(), stream, recordId);
            return true;
        });
        return Boolean.TRUE.equals(done);
    }

    /** XADD MAXLEN ~ n: Valkey 메모리가 끝없이 늘지 않게 오래된 항목을 대략 n개 기준으로 자른다. 0 이하면 자르지 않는다. */
    static XAddOptions addOptions(long maxLen) {
        return maxLen > 0 ? XAddOptions.maxlen(maxLen).approximateTrimming(true) : XAddOptions.none();
    }

    static Map<String, String> toEnvelope(OutboxRepository.OutboxRow row) {
        Map<String, String> envelope = new LinkedHashMap<>();
        envelope.put("eventId", row.eventId());
        envelope.put("eventType", row.eventType());
        envelope.put("aggregateType", row.aggregateType());
        envelope.put("aggregateId", row.aggregateId());
        envelope.put("aggregateRevision", String.valueOf(row.aggregateRevision()));
        envelope.put("schemaVersion", row.schemaVersion());
        envelope.put("occurredAt", format(row.occurredAt()));
        envelope.put("payload", row.payload());
        return envelope;
    }

    private static String format(OffsetDateTime t) {
        return t == null ? "" : Times.iso(t);
    }

    private void warnOnce(String message, String detail) {
        if (!warned) {
            log.warn(message, detail);
            warned = true;
        }
    }

    private static String rootMessage(Throwable e) {
        while (e.getCause() != null && e.getCause() != e) e = e.getCause();
        return String.valueOf(e.getMessage());
    }
}
