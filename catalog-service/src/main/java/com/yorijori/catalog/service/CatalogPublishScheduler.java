package com.yorijori.catalog.service;

import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 바뀐 상품의 판을 올린 뒤(EVT-006) 추천용 발행판(API-CAT-I05)을 이어서 만든다. 둘을 따로 실행하면 새 판이 추천판에
 * 담기기 전까지 그 상품이 낀 홈 카드 묶음을 취향 서비스가 내보내지 못한다.
 */
@Slf4j
@Component
@EnableScheduling
public class CatalogPublishScheduler {
    private final ProductChangePublisher changes;
    private final RecommendationPublisher recommendations;
    private final boolean changesEnabled;
    private final boolean recommendationsEnabled;

    public CatalogPublishScheduler(ProductChangePublisher changes, RecommendationPublisher recommendations,
            @Value("${catalog.product-changed.publish-schedule-enabled:false}") boolean changesEnabled,
            @Value("${catalog.recommendation.publish-schedule-enabled:false}") boolean recommendationsEnabled) {
        this.changes = changes;
        this.recommendations = recommendations;
        this.changesEnabled = changesEnabled;
        this.recommendationsEnabled = recommendationsEnabled;
    }

    // 상품 적재가 끝났는지 알려 주는 신호가 없어 주기적으로 확인한다. 바뀐 내용이 없으면 아무것도 남기지 않는다.
    @Scheduled(initialDelay = 1, fixedDelay = 10, timeUnit = TimeUnit.MINUTES)
    public void publish() {
        // 다른 서버가 판을 올리는 중이면 그 서버가 이어서 발행한다. 실패하면 예외로 끝나 옛 판의 추천판을 내지 않는다.
        if (changesEnabled && !changes.publish()) {
            return;
        }
        if (!recommendationsEnabled) {
            return;
        }
        try {
            recommendations.publish();
        } catch (IllegalStateException e) {
            // 데이터가 아직 준비되지 않은 상태다. 이미 발행한 판은 그대로 제공한다.
            log.warn(e.getMessage());
        }
    }
}
