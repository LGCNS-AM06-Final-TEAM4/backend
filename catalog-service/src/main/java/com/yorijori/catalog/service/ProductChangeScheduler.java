package com.yorijori.catalog.service;

import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "catalog.product-changed.publish-schedule-enabled", havingValue = "true")
@RequiredArgsConstructor
public class ProductChangeScheduler {
    private final ProductChangePublisher publisher;

    // 상품 적재가 끝났는지 알려 주는 신호가 없어 주기적으로 확인한다. 바뀐 상품이 없으면 아무것도 남기지 않는다.
    @Scheduled(initialDelay = 1, fixedDelay = 10, timeUnit = TimeUnit.MINUTES)
    void publish() {
        publisher.publish();
    }
}
