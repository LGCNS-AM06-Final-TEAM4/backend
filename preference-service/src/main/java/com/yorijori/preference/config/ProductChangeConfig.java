package com.yorijori.preference.config;

import com.yorijori.common.event.EventSubscription;
import com.yorijori.preference.service.ProductChangeService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** EVT-006. 상품서비스가 이벤트와 추천판의 상품 판 번호를 통일하기 전에는 켜지 않는다. */
@Configuration
@ConditionalOnProperty(name = "events.product-changed.enabled", havingValue = "true")
public class ProductChangeConfig {

    @Bean
    EventSubscription productChangedSubscription(ProductChangeService products,
            @Value("${events.product-changed.stream}") String stream,
            @Value("${events.product-changed.event-type}") String eventType) {
        return EventSubscription.of(stream, eventType, ProductChangeService.CONSUMER_NAME,
                ProductChangeService.SOURCE_SERVICE, products::apply);
    }
}
