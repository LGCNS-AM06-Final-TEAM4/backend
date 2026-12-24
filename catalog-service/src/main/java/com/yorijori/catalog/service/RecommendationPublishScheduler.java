package com.yorijori.catalog.service;

import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@EnableScheduling
@ConditionalOnProperty(name = "catalog.recommendation.publish-schedule-enabled", havingValue = "true")
@RequiredArgsConstructor
public class RecommendationPublishScheduler {
    private final RecommendationPublisher publisher;

    // 상품 적재가 끝났는지 알려 주는 신호가 없어 주기적으로 확인한다. 내용이 같으면 새로 발행하지 않는다.
    @Scheduled(initialDelay = 1, fixedDelay = 10, timeUnit = TimeUnit.MINUTES)
    void publish() {
        try {
            publisher.publish();
        } catch (IllegalStateException e) {
            // 데이터가 아직 준비되지 않은 상태다. 이미 발행한 판은 그대로 제공한다.
            log.warn(e.getMessage());
        }
    }
}
