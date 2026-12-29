package com.yorijori.preference.config;

import com.yorijori.common.event.EventSubscription;
import com.yorijori.preference.service.WithdrawalService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WithdrawalConfig {

    /** EVT-001. 차단을 먼저 커밋해야 해서 트랜잭션과 inbox 기록을 서비스가 직접 관리한다. */
    @Bean
    EventSubscription userWithdrawnSubscription(WithdrawalService withdrawals,
            @Value("${events.user-withdrawn.stream}") String stream,
            @Value("${events.user-withdrawn.event-type}") String eventType) {
        return EventSubscription.selfManaged(stream, eventType, WithdrawalService.CONSUMER_NAME,
                WithdrawalService.SOURCE_SERVICE, withdrawals::handle);
    }
}
