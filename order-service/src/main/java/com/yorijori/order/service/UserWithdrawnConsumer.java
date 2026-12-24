package com.yorijori.order.service;

import com.yorijori.order.domain.InvalidEventException;
import com.yorijori.order.dto.UserWithdrawnEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * EVT-001(회원 탈퇴)을 Redis Streams에서 읽어 UserWithdrawnHandler에 넘긴다.
 * 수명 누락·불일치 등 InvalidEventException은 RedisStreamConsumerSupport가 '{stream}:dead'로 격리한다.
 */
@Component
@ConditionalOnProperty(name = "events.user-withdrawn.enabled", havingValue = "true")
public class UserWithdrawnConsumer extends RedisStreamConsumerSupport {

    private final UserWithdrawnHandler handler;
    private final ObjectMapper json;

    public UserWithdrawnConsumer(StringRedisTemplate redis, UserWithdrawnHandler handler, ObjectMapper json,
                                 @Value("${events.user-withdrawn.stream}") String stream,
                                 @Value("${events.user-withdrawn.event-type}") String eventType,
                                 @Value("${events.user-withdrawn.group}") String group) {
        super(redis, "EVT-001", "evt-001-consumer", stream, eventType, group);
        this.handler = handler;
        this.json = json;
    }

    @Override
    protected void handleMessage(Map<String, String> envelope, String payload) {
        UserWithdrawnEvent event = json.readValue(payload, UserWithdrawnEvent.class);
        if (event == null) {
            throw new InvalidEventException("payload 없음");
        }
        handler.handle(envelope.get("eventId"), event);
    }
}
