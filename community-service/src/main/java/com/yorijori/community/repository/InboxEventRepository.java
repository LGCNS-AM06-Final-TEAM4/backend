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
}
