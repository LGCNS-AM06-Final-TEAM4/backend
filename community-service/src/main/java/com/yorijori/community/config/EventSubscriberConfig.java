package com.yorijori.community.config;

import com.yorijori.common.event.EventSubscription;
import com.yorijori.community.service.ProductChangedService;
import com.yorijori.community.service.ProfileChangedService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 구독할 이벤트를 common-event에 등록한다. 읽기·재시도·격리와 중복 확인은 모듈이 한다.
 * consumerName은 inbox_event의 키라서 바꾸면 이미 처리한 이벤트를 다시 처리한다.
 */
@Configuration
public class EventSubscriberConfig {

    /** EVT-006 상품 변경 */
    @Bean
    EventSubscription productChangedSubscription(
            ProductChangedService productChangedService,
            @Value("${events.product-changed.stream}") String stream,
            @Value("${events.product-changed.event-type}") String eventType) {
        return EventSubscription.of(stream, eventType, ProductChangedService.CONSUMER_NAME, "catalog-service",
                productChangedService::apply);
    }

    /**
     * EVT-004 프로필 변경. 같은 스트림의 UserWithdrawn(EVT-001)은 아직 처리하지 않는다.
     * events.ignored에 적으면 버려지므로 적지 않는다.
     */
    @Bean
    EventSubscription profileChangedSubscription(
            ProfileChangedService profileChangedService,
            @Value("${events.profile-changed.stream}") String stream,
            @Value("${events.profile-changed.event-type}") String eventType) {
        return EventSubscription.of(stream, eventType, ProfileChangedService.CONSUMER_NAME, "identity-service",
                profileChangedService::apply);
    }
}
