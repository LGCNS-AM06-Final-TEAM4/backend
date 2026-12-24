package com.yorijori.community.config;

import com.yorijori.community.service.EventStreamSubscriber;
import com.yorijori.community.service.ProductChangedService;
import com.yorijori.community.service.ProfileChangedService;
import java.time.Duration;
import java.util.Map;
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
        return new EventStreamSubscriber(redis, stream, group, retryDelay,
                Map.of(eventType, productChangedService::apply));
    }

    /** EVT-004 프로필 변경 */
    @Bean
    EventStreamSubscriber identityEventSubscriber(
            StringRedisTemplate redis,
            ProfileChangedService profileChangedService,
            @Value("${events.group}") String group,
            @Value("${events.retry-delay}") Duration retryDelay,
            @Value("${events.profile-changed.stream}") String stream,
            @Value("${events.profile-changed.event-type}") String eventType) {
        return new EventStreamSubscriber(redis, stream, group, retryDelay,
                Map.of(eventType, profileChangedService::apply));
    }
}
