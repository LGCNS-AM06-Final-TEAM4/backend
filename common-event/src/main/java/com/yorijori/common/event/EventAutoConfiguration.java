package com.yorijori.common.event;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** common-event를 의존하는 서비스에 outbox · inbox와 발행 · 구독 스레드를 등록한다. */
@AutoConfiguration(
        after = {DataRedisAutoConfiguration.class, JdbcClientAutoConfiguration.class, JacksonAutoConfiguration.class},
        afterName = "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration")
@EnableConfigurationProperties(EventProperties.class)
public class EventAutoConfiguration {

    @Bean
    EventInbox eventInbox(JdbcClient jdbc) {
        return new EventInbox(jdbc);
    }

    @Bean
    EventOutbox eventOutbox(JdbcClient jdbc, JsonMapper json) {
        return new EventOutbox(jdbc, json);
    }

    @Bean
    @ConditionalOnProperty(name = "events.enabled", havingValue = "true", matchIfMissing = true)
    EventWorkers eventWorkers(EventProperties props, ObjectProvider<EventSubscription> subscriptions,
                              StringRedisTemplate redis, EventInbox inbox, EventOutbox outbox,
                              PlatformTransactionManager transactionManager) {
        return EventWorkers.create(props, subscriptions.orderedStream().toList(), redis, inbox, outbox,
                new TransactionTemplate(transactionManager));
    }
}
