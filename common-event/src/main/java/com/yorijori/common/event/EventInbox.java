package com.yorijori.common.event;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 서비스 자기 스키마의 inbox_event. 업무 데이터와 같은 트랜잭션에서 기록해야 중복을 막을 수 있다.
 *
 * <p>어느 메서드든 부르는 순간 같은 consumer · 같은 대상의 처리를 트랜잭션이 끝날 때까지 하나로 줄 세운다.
 * 그래서 태스크가 둘이어도 {@link #maxRevision}으로 확인한 결과가 업무 데이터를 쓸 때까지 그대로다.
 */
public class EventInbox {

    private final JdbcClient jdbc;

    public EventInbox(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 처음 받은 이벤트면 기록하고 true, 이미 처리했으면 false. 다른 태스크가 처리 중이면 끝날 때까지 기다린다.
     * 트랜잭션 밖에서 부르면 업무 데이터와 따로 커밋되므로 막는다.
     */
    public boolean markProcessed(String consumerName, String sourceService, EventEnvelope event) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("inbox 기록은 업무 데이터와 같은 트랜잭션에서 해야 합니다.");
        }
        lock(consumerName, event.aggregateId());
        return jdbc.sql("""
                        INSERT INTO inbox_event
                               (consumer_name, event_id, source_service, aggregate_id, aggregate_revision)
                        VALUES (:consumerName, :eventId, :sourceService, :aggregateId, :aggregateRevision)
                        ON CONFLICT (consumer_name, event_id) DO NOTHING
                        """)
                .param("consumerName", consumerName)
                .param("eventId", event.eventId())
                .param("sourceService", sourceService)
                .param("aggregateId", event.aggregateId())
                .param("aggregateRevision", event.aggregateRevision())
                .update() == 1;
    }

    /**
     * 이 이벤트를 빼고, 같은 대상에서 지금까지 처리한 가장 큰 aggregateRevision. 없으면 -1.
     * 업무 데이터를 쓰는 트랜잭션 안에서 부른다. 밖에서 부르면 확인한 뒤 바로 바뀔 수 있다.
     */
    public long maxRevision(String consumerName, String aggregateId, String exceptEventId) {
        lock(consumerName, aggregateId);
        return jdbc.sql("""
                        SELECT COALESCE(MAX(aggregate_revision), -1)
                          FROM inbox_event
                         WHERE consumer_name = :consumerName
                           AND aggregate_id = :aggregateId
                           AND event_id <> :eventId
                        """)
                .param("consumerName", consumerName)
                .param("aggregateId", aggregateId)
                .param("eventId", exceptEventId)
                .query(Long.class)
                .single();
    }

    /**
     * 트랜잭션이 끝나면 저절로 풀린다. 같은 트랜잭션에서 여러 번 불러도 된다.
     * 확인하는 SQL과 나눠 보내야 한다. 한 SQL로 합치면 잠금을 기다리기 전의 상태를 읽는다.
     */
    private void lock(String consumerName, String aggregateId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('inbox:' || :consumerName || ':' || :aggregateId, 0))")
                .param("consumerName", consumerName)
                .param("aggregateId", aggregateId)
                .query(rs -> { });
    }
}
