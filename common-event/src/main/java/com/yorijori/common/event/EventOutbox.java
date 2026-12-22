package com.yorijori.common.event;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 서비스 자기 스키마의 outbox_event. 업무 데이터와 같은 트랜잭션에서 {@link #append}로 남기면 발행 스레드가 보낸다.
 *
 * <p>attempt_count는 "마지막으로 발행 대기가 된 뒤 시도한 횟수"다. 발행에 성공하거나 이벤트 자체 문제로 실패하면 1 늘고,
 * DB · Redis 장애는 세지 않으며, 재발행을 요청하면 0으로 돌아간다.
 */
public class EventOutbox {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public EventOutbox(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** 이벤트를 남기고 새 eventId를 돌려준다. 트랜잭션 밖에서 부르면 업무 데이터와 따로 커밋되므로 막는다. */
    public String append(String eventType, String aggregateType, String aggregateId, long aggregateRevision,
                         String schemaVersion, OffsetDateTime occurredAt, Object payload) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("outbox 기록은 업무 데이터와 같은 트랜잭션에서 해야 합니다.");
        }
        JsonNode node = json.valueToTree(payload);
        PayloadRules.check(node);
        EventEnvelope event = new EventEnvelope(UUID.randomUUID().toString(), eventType, aggregateType, aggregateId,
                aggregateRevision, schemaVersion, occurredAt, node.toString());
        jdbc.sql("""
                        INSERT INTO outbox_event
                               (event_id, event_type, aggregate_type, aggregate_id, aggregate_revision,
                                schema_version, payload, occurred_at)
                        VALUES (:eventId, :eventType, :aggregateType, :aggregateId, :aggregateRevision,
                                :schemaVersion, CAST(:payload AS jsonb), :occurredAt)
                        """)
                .param("eventId", event.eventId())
                .param("eventType", event.eventType())
                .param("aggregateType", event.aggregateType())
                .param("aggregateId", event.aggregateId())
                .param("aggregateRevision", event.aggregateRevision())
                .param("schemaVersion", event.schemaVersion())
                .param("payload", event.payload())
                .param("occurredAt", event.occurredAt())
                .update();
        return event.eventId();
    }

    /**
     * 이미 발행했거나 시도 횟수를 다 써서 멈춘 이벤트를 같은 eventId로 다시 발행하게 한다. 되돌린 건수를 돌려준다.
     * 받는 쪽은 inbox로 중복을 거르므로 놓친 이벤트만 새로 처리된다.
     */
    public int requeue(Collection<String> eventIds) {
        if (eventIds.isEmpty()) {
            return 0;
        }
        return jdbc.sql("""
                        UPDATE outbox_event
                           SET published_at = NULL, attempt_count = 0
                         WHERE event_id IN (:eventIds)
                           AND (published_at IS NOT NULL OR attempt_count > 0)
                        """)
                .param("eventIds", eventIds)
                .update();
    }

    /**
     * 발행 시각이 [from, to]인 이벤트를 오래된 것부터 limit건까지 다시 발행하게 한다. eventId를 모를 때 쓴다.
     * 다시 발행한 이벤트는 published_at이 지금으로 바뀌므로, 0이 나올 때까지 같은 값으로 되풀이하면 된다.
     * limit은 그 스트림의 길이 제한보다 작게 잡는다. 크면 다시 보낸 이벤트가 또 잘린다.
     *
     * @param to DB 시각으로 이미 지난 때여야 한다. 아니면 방금 다시 보낸 이벤트가 또 걸려 끝없이 되풀이된다
     */
    public int requeuePublishedBetween(String eventType, OffsetDateTime from, OffsetDateTime to, int limit) {
        if (to.isAfter(jdbc.sql("SELECT CURRENT_TIMESTAMP").query(OffsetDateTime.class).single())) {
            throw new IllegalArgumentException("재발행 구간의 끝은 지금보다 앞이어야 합니다: " + to);
        }
        return jdbc.sql("""
                        UPDATE outbox_event
                           SET published_at = NULL, attempt_count = 0
                         WHERE event_id IN (SELECT event_id
                                              FROM outbox_event
                                             WHERE event_type = :eventType
                                               AND published_at BETWEEN :from AND :to
                                             ORDER BY published_at, event_id
                                             LIMIT :limit)
                        """)
                .param("eventType", eventType)
                .param("from", from)
                .param("to", to)
                .param("limit", limit)
                .update();
    }

    /** 한 대상의 마지막 이벤트를 같은 eventId로 다시 발행하게 한다. 아직 발행 대기 중이면 곧 나가므로 0이다. */
    public int requeueLatest(String eventType, String aggregateId) {
        return jdbc.sql("""
                        UPDATE outbox_event
                           SET published_at = NULL, attempt_count = 0
                         WHERE event_id = (SELECT event_id
                                             FROM outbox_event
                                            WHERE event_type = :eventType
                                              AND aggregate_id = :aggregateId
                                            ORDER BY aggregate_revision DESC, occurred_at DESC, event_id DESC
                                            LIMIT 1)
                           AND (published_at IS NOT NULL OR attempt_count > 0)
                        """)
                .param("eventType", eventType)
                .param("aggregateId", aggregateId)
                .update();
    }

    record Row(String eventId, String eventType, String aggregateType, String aggregateId, long aggregateRevision,
               String schemaVersion, String payload, OffsetDateTime occurredAt, int attemptCount) {

        EventEnvelope toEnvelope() {
            return new EventEnvelope(eventId, eventType, aggregateType, aggregateId, aggregateRevision, schemaVersion,
                    occurredAt, payload);
        }
    }

    List<String> findPendingIds(Collection<String> eventTypes, int maxAttempts, int limit) {
        return jdbc.sql("""
                        SELECT event_id
                          FROM outbox_event
                         WHERE published_at IS NULL
                           AND event_type IN (:eventTypes)
                           AND attempt_count < :maxAttempts
                         ORDER BY occurred_at, aggregate_revision, event_id
                         LIMIT :limit
                        """)
                .param("eventTypes", eventTypes)
                .param("maxAttempts", maxAttempts)
                .param("limit", limit)
                .query(String.class)
                .list();
    }

    /** 다른 태스크가 보내는 중이면 비어 있다. 트랜잭션 안에서 부른다. */
    Optional<Row> lockPending(String eventId) {
        return jdbc.sql("""
                        SELECT event_id, event_type, aggregate_type, aggregate_id, aggregate_revision, schema_version,
                               payload::text AS payload, occurred_at, attempt_count
                          FROM outbox_event
                         WHERE event_id = :eventId
                           AND published_at IS NULL
                           FOR UPDATE SKIP LOCKED
                        """)
                .param("eventId", eventId)
                .query((rs, rowNum) -> new Row(rs.getString("event_id"), rs.getString("event_type"),
                        rs.getString("aggregate_type"), rs.getString("aggregate_id"),
                        rs.getLong("aggregate_revision"), rs.getString("schema_version"), rs.getString("payload"),
                        rs.getObject("occurred_at", OffsetDateTime.class), rs.getInt("attempt_count")))
                .optional();
    }

    void markPublished(String eventId) {
        jdbc.sql("""
                        UPDATE outbox_event
                           SET published_at = CURRENT_TIMESTAMP, attempt_count = attempt_count + 1
                         WHERE event_id = :eventId
                        """)
                .param("eventId", eventId)
                .update();
    }

    /** 실패를 기록하고 지금까지의 시도 횟수를 돌려준다. */
    int recordFailure(String eventId) {
        return jdbc.sql("""
                        UPDATE outbox_event
                           SET attempt_count = attempt_count + 1
                         WHERE event_id = :eventId
                        RETURNING attempt_count
                        """)
                .param("eventId", eventId)
                .query(Integer.class)
                .single();
    }
}
