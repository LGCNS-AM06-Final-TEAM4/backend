package com.yorijori.identity.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 탈퇴 처리 실패 건의 재시도 설정입니다.
 *
 * @param retryDelays 재시도 간격. 개수가 곧 재시도 횟수입니다
 * @param checkDelay  재시도할 것이 있는지 확인하는 간격
 */
@ConfigurationProperties("identity.withdrawal")
public record WithdrawalProperties(List<Duration> retryDelays, Duration checkDelay) {

    public WithdrawalProperties {
        if (retryDelays == null || retryDelays.isEmpty()
                || retryDelays.stream().anyMatch(delay -> delay.isZero() || delay.isNegative())) {
            throw new IllegalArgumentException("identity.withdrawal.retry-delays에는 0보다 긴 간격이 하나 이상 필요합니다");
        }
    }
}
