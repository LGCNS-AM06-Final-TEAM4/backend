package com.yorijori.common.event;

import java.util.List;
import java.util.Map;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * outbox_event에 쌓인 이벤트를 오래된 것부터 스트림으로 보낸다. 한 건이 트랜잭션 하나다.
 *
 * <p>보낸 뒤 기록하기 전에 멈추면 같은 eventId로 한 번 더 보낸다(최소 한 번). 태스크가 둘이면 행 잠금으로 나눠 보내므로
 * 같은 대상의 이벤트 순서가 바뀔 수 있다. 받는 쪽은 aggregateRevision으로 가려야 한다.
 */
class EventOutboxPublisher extends EventWorker {

    private final EventOutbox outbox;
    private final StreamOperations<String, String, String> streams;
    private final EventProperties props;
    private final TransactionTemplate tx;

    EventOutboxPublisher(EventOutbox outbox, StringRedisTemplate redis, EventProperties props,
                         TransactionTemplate tx) {
        super("event-outbox", props.retryDelay());
        this.outbox = outbox;
        this.streams = redis.opsForStream();
        this.props = props;
        this.tx = tx;
    }

    @Override
    void work() throws InterruptedException {
        if (publishPending() < props.outbox().batchSize()) {
            Thread.sleep(props.outbox().pollDelay().toMillis());
        }
    }

    /** 한 묶음을 보내고 보낸 건수를 돌려준다. */
    int publishPending() {
        Map<String, String> routes = props.outbox().streams();
        List<String> ids = outbox.findPendingIds(routes.keySet(), props.outbox().maxAttempts(),
                props.outbox().batchSize());
        int published = 0;
        for (String eventId : ids) {
            try {
                if (Boolean.TRUE.equals(tx.execute(status -> publish(eventId, routes)))) {
                    published++;
                }
            } catch (RuntimeException e) {
                if (Failures.isOutage(e) || Thread.currentThread().isInterrupted()) {
                    throw e; // 순서가 바뀌지 않게 여기서 멈춘다
                }
                recordFailure(eventId, e);
            }
        }
        return published;
    }

    private boolean publish(String eventId, Map<String, String> routes) {
        EventOutbox.Row row = outbox.lockPending(eventId).orElse(null);
        if (row == null) {
            return false;
        }
        String stream = routes.get(row.eventType());
        RecordId streamId = streams.add(stream, row.toEnvelope().toFields(),
                XAddOptions.maxlen(props.maxLenOf(stream)).approximateTrimming(true));
        outbox.markPublished(eventId);
        log.info("이벤트 발행: eventType={}, eventId={}, stream={}, streamId={}", row.eventType(), eventId, stream,
                streamId);
        return true;
    }

    private void recordFailure(String eventId, RuntimeException cause) {
        int attempts = tx.execute(status -> outbox.recordFailure(eventId));
        if (attempts >= props.outbox().maxAttempts()) {
            log.error("이벤트 발행을 멈춤. 원인을 고친 뒤 재발행해야 함: eventId={}, 시도={}, 원인={}", eventId, attempts,
                    Failures.summary(cause));
        } else {
            log.warn("이벤트 발행 실패: eventId={}, 시도={}, 원인={}", eventId, attempts, Failures.summary(cause));
        }
    }
}
