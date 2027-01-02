package com.yorijori.preference.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 비동기 추천 재계산 정책. 기능명세의 초기값이며 부하 검증 결과가 아니다.
 *
 * @param retryDelays 재시도 직전 대기 시간. 목록 길이가 최대 재시도 횟수다. 빈 목록이면 재시도하지 않는다.
 * @param warning     계산 한 번이 이 시간을 넘으면 경고 로그를 남긴다.
 * @param budget      비동기 계산 한 번의 제한 시간. 넘긴 결과는 발행하지 않는다.
 */
@ConfigurationProperties("preference.recommendation")
public record RecommendationProperties(List<Duration> retryDelays, Duration warning, Duration budget) {
    public RecommendationProperties {
        retryDelays = retryDelays == null ? List.of(Duration.ofMillis(100),Duration.ofMillis(300)) : List.copyOf(retryDelays);
        warning = warning == null ? Duration.ofMillis(100) : warning;
        budget = budget == null ? Duration.ofMillis(500) : budget;
        if (retryDelays.stream().anyMatch(Duration::isNegative) || warning.compareTo(Duration.ZERO)<=0 || budget.compareTo(warning)<0) {
            throw new IllegalArgumentException("preference.recommendation");
        }
    }

    public static RecommendationProperties defaults() {
        return new RecommendationProperties(null,null,null);
    }
}
