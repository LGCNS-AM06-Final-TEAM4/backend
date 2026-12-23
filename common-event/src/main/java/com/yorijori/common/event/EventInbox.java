package com.yorijori.common.event;

import org.springframework.jdbc.core.simple.JdbcClient;

/** 서비스 자기 스키마의 inbox_event. 업무 데이터와 같은 트랜잭션에서 기록해야 중복을 막을 수 있다. */
public class EventInbox {

    private final JdbcClient jdbc;

    public EventInbox(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 처음 받은 이벤트면 기록하고 true, 이미 처리했으면 false. 다른 태스크가 처리 중이면 끝날 때까지 기다린다. */
    public boolean markProcessed(String consumerName, String sourceService, EventEnvelope event) {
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

    /** 이 이벤트를 빼고, 같은 대상에서 지금까지 처리한 가장 큰 aggregateRevision. 없으면 -1. */
    public long maxRevision(String consumerName, String aggregateId, String exceptEventId) {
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
}
