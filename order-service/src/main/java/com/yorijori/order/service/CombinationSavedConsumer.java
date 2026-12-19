package com.yorijori.order.service;

import com.yorijori.order.domain.InvalidEventException;
import com.yorijori.order.dto.CombinationSavedEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * EVT-005를 Redis Streams에서 읽어 CombinationSavedHandler에 넘긴다.
 * 공통 구독·재시도·격리 로직은 RedisStreamConsumerSupport를 쓴다.
 */
@Component
@ConditionalOnProperty(name = "events.combination-saved.enabled", havingValue = "true")
public class CombinationSavedConsumer extends RedisStreamConsumerSupport {

    private final CombinationSavedHandler handler;
    private final ObjectMapper json;

    public CombinationSavedConsumer(StringRedisTemplate redis, CombinationSavedHandler handler, ObjectMapper json,
                                    @Value("${events.combination-saved.stream}") String stream,
                                    @Value("${events.combination-saved.event-type}") String eventType,
                                    @Value("${events.combination-saved.group}") String group) {
        super(redis, "EVT-005", "evt-005-consumer", stream, eventType, group);
        this.handler = handler;
        this.json = json;
    }

    @Override
    protected void handleMessage(Map<String, String> envelope, String payload) {
        CombinationSavedEvent event = json.readValue(payload, CombinationSavedEvent.class);
        if (event == null) {
            throw new InvalidEventException("payload 없음");
        }
        handler.handle(event);
    }
}
