package com.yorijori.common.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 서비스가 의존성과 설정만 넣었을 때 실제로 이어지는지 본다. */
class EventAutoConfigurationTest extends EventTestSupport {

    @Configuration
    static class Subscriber {

        @Bean
        EventSubscription sample(@Value("${sample.stream}") String stream, @Value("${sample.type}") String type,
                                 EventTestSupport.Service service) {
            return EventSubscription.of(stream, type, "consumer.sample", "test", service::apply);
        }
    }

    private ApplicationContextRunner app() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class,
                        DataSourceTransactionManagerAutoConfiguration.class, JdbcTemplateAutoConfiguration.class,
                        JdbcClientAutoConfiguration.class, DataRedisAutoConfiguration.class,
                        JacksonAutoConfiguration.class, EventAutoConfiguration.class))
                .withBean(EventTestSupport.Service.class, () -> service)
                .withUserConfiguration(Subscriber.class)
                .withPropertyValues(
                        "spring.datasource.url=" + POSTGRES.getJdbcUrl() + "&currentSchema=" + name,
                        "spring.datasource.username=" + name + "_svc",
                        "spring.datasource.password=" + POSTGRES.getPassword(),
                        "spring.data.redis.host=" + VALKEY.getHost(),
                        "spring.data.redis.port=" + VALKEY.getMappedPort(6379),
                        "spring.data.redis.timeout=2s",
                        "sample.stream=" + stream, "sample.type=Sample",
                        "events.outbox.streams.Sample=" + stream,
                        "events.max-len-by-stream." + stream + "=20000");
    }

    @Test
    void 설정만_넣으면_발행부터_처리까지_이어진다() {
        app().withPropertyValues("events.group=" + group).run(context -> {
            assertThat(context).hasNotFailed();
            EventProperties props = context.getBean(EventProperties.class);
            assertThat(props.maxLenOf(stream)).isEqualTo(20_000);
            assertThat(props.maxLenOf("other")).isEqualTo(10_000);
            assertThat(props.deadMaxLen()).isEqualTo(1_000);
            assertThat(props.deadStreamOf(stream)).isEqualTo(dead);

            service.append("Sample", 1);
            await("처리", () -> service.appliedRevisions().equals(java.util.List.of(1L)) && service.pending() == 0);
        });
    }

    @Test
    void 그룹_이름이_없거나_길이_제한이_0이면_시작하지_않는다() {
        app().run(context -> assertThat(context).getFailure().rootCause().hasMessageContaining("events.group"));
        app().withPropertyValues("events.group=" + group, "events.max-len=0")
                .run(context -> assertThat(context).getFailure().rootCause().hasMessageContaining("events.max-len"));
    }

    @Test
    void 끄면_스레드는_없고_outbox_기록은_된다() {
        app().withPropertyValues("events.enabled=false").run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(EventWorkers.class);
            String eventId = service.tx.execute(status -> context.getBean(EventOutbox.class).append("Sample", "sample",
                    "a1", 1, "v1", java.time.OffsetDateTime.now(), Map.of()));
            assertThat(service.outboxRow(eventId)).containsEntry("published_at", null);
        });
    }
}
