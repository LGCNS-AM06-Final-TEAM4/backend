package com.yorijori.order.service;

import com.yorijori.order.domain.InvalidEventException;
import com.yorijori.order.dto.ProductChangedEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * EVT-006(상품 변경)을 Redis Streams에서 읽어 ProductChangedHandler에 넘긴다.
 * 공통 구독·재시도·격리 로직은 RedisStreamConsumerSupport를 쓴다.
 */
@Component
@ConditionalOnProperty(name = "events.product-changed.enabled", havingValue = "true")
public class ProductChangedConsumer extends RedisStreamConsumerSupport {

    private final ProductChangedHandler handler;
    private final ObjectMapper json;

    public ProductChangedConsumer(StringRedisTemplate redis, ProductChangedHandler handler, ObjectMapper json,
                                  @Value("${events.product-changed.stream}") String stream,
                                  @Value("${events.product-changed.event-type}") String eventType,
                                  @Value("${events.product-changed.group}") String group) {
        super(redis, "EVT-006", "evt-006-consumer", stream, eventType, group);
        this.handler = handler;
        this.json = json;
    }

    @Override
    protected void handleMessage(Map<String, String> envelope, String payload) {
        ProductChangedEvent parsed = json.readValue(payload, ProductChangedEvent.class);
        if (parsed == null) {
            throw new InvalidEventException("payload 없음");
        }
        ProductChangedEvent event = parsed.withDefaults(envelope.get("eventId"), envelope.get("occurredAt"));
        handler.handle(event);
    }
}
