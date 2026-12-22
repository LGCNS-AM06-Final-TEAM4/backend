package com.yorijori.community.config;

import com.yorijori.community.service.EventStreamSubscriber;
import com.yorijori.community.service.ProductChangedService;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

@Configuration
@ConditionalOnProperty(name = "events.enabled", havingValue = "true")
public class EventSubscriberConfig {

    /** EVT-006 상품 변경 */
    @Bean
    EventStreamSubscriber productChangedSubscriber(
            StringRedisTemplate redis,
            ProductChangedService productChangedService,
            @Value("${events.group}") String group,
            @Value("${events.retry-delay}") Duration retryDelay,
            @Value("${events.product-changed.stream}") String stream,
            @Value("${events.product-changed.event-type}") String eventType) {
        return new EventStreamSubscriber(redis, stream, group, eventType, retryDelay, productChangedService::apply);
    }
}
