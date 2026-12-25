package com.yorijori.catalog.service;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "catalog.search.popular-schedule-enabled", havingValue = "true")
@RequiredArgsConstructor
public class PopularSearchScheduler {
    private final PopularSearchService popular;

    // 정각에 서버가 꺼져 있었거나 실패했어도 채우도록 1분마다 확인한다. 정각 직전 선택이 저장될 시간으로 5초를 둔다.
    @Scheduled(cron = "5 * * * * *")
    void publish() { popular.publish(); }

    @Scheduled(cron = "30 10 * * * *")
    void deleteExpiredExecutions() { popular.deleteExpiredExecutions(); }
}
