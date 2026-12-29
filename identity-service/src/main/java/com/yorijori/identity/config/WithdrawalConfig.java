package com.yorijori.identity.config;

import com.yorijori.common.event.EventSubscription;
import com.yorijori.identity.service.WithdrawalResultService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
@EnableConfigurationProperties(WithdrawalProperties.class)
public class WithdrawalConfig {

    /** EVT-007 탈퇴 처리 결과. 보내는 서비스가 여럿이라 inbox에 적을 발행 서비스를 payload에서 읽습니다. */
    @Bean
    EventSubscription withdrawalProcessedSubscription(
            WithdrawalResultService results,
            @Value("${events.withdrawal-processed.stream}") String stream,
            @Value("${events.withdrawal-processed.event-type}") String eventType) {
        return EventSubscription.selfManaged(stream, eventType, WithdrawalResultService.CONSUMER_NAME,
                "withdrawal-participants", results::apply);
    }
}
