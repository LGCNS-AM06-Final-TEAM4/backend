package com.yorijori.community.repository;

import com.yorijori.community.dto.EventEnvelope;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 이미 처리한 이벤트 기록. 업무 데이터와 같은 트랜잭션에서 남긴다. */
@Repository
public class InboxEventRepository {

    private final JdbcClient jdbc;

    public InboxEventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 처음 받은 이벤트면 기록하고 true, 이미 처리했으면 false. */
    public boolean saveIfNew(String consumerName, String sourceService, EventEnvelope event) {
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

    /** 방금 기록한 이벤트가 같은 aggregate에서 가장 새것이면 true. 이미 처리한 revision 이하면 false. */
    public boolean isLatest(String consumerName, EventEnvelope event) {
        return jdbc.sql("""
                        SELECT NOT EXISTS (SELECT 1 FROM inbox_event
                                            WHERE consumer_name = :consumerName
                                              AND aggregate_id = :aggregateId
                                              AND aggregate_revision >= :aggregateRevision
                                              AND event_id <> :eventId)
                        """)
                .param("consumerName", consumerName)
                .param("aggregateId", event.aggregateId())
                .param("aggregateRevision", event.aggregateRevision())
                .param("eventId", event.eventId())
                .query(Boolean.class)
                .single();
    }
}
