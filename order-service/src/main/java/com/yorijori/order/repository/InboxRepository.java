package com.yorijori.order.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** orders__inbox_event: 이미 처리한 이벤트 기록. 업무 데이터와 같은 트랜잭션에서 남긴다. */
@Repository
public class InboxRepository {

    private final JdbcClient jdbc;

    public InboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 처음 받은 이벤트면 기록하고 true, 이미 처리한 이벤트면 false. */
    public boolean markProcessed(String consumerName, String eventId, String sourceService, String aggregateId,
                                 long aggregateRevision) {
        return jdbc.sql("""
                        INSERT INTO orders__inbox_event
                               (consumer_name, event_id, source_service, aggregate_id, aggregate_revision)
                        VALUES (:consumer, :eventId, :source, :aggregateId, :revision)
                        ON CONFLICT (consumer_name, event_id) DO NOTHING
                        """)
                .param("consumer", consumerName).param("eventId", eventId).param("source", sourceService)
                .param("aggregateId", aggregateId).param("revision", aggregateRevision).update() == 1;
    }

    /** 이 이벤트 말고, 같은 대상에서 지금까지 처리한 가장 큰 revision (없으면 -1). */
    public long maxRevision(String consumerName, String aggregateId, String exceptEventId) {
        return jdbc.sql("""
                        SELECT COALESCE(max(aggregate_revision), -1) FROM orders__inbox_event
                         WHERE consumer_name = :consumer AND aggregate_id = :aggregateId AND event_id <> :eventId
                        """)
                .param("consumer", consumerName).param("aggregateId", aggregateId).param("eventId", exceptEventId)
                .query(Long.class).single();
    }
}
