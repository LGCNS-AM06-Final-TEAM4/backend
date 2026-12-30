package com.yorijori.preference;

import static org.assertj.core.api.Assertions.assertThat;

import com.yorijori.common.event.EventOutbox;
import com.yorijori.common.event.EventSubscription;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.context.ActiveProfiles;

/** 테스트 공통 설정이 이벤트 스레드만 끄고 운영 설정은 가리지 않는지 확인한다. */
@SpringBootTest
@ActiveProfiles("test")
class EventConfigurationTest {
    @Autowired ApplicationContext context;
    @Autowired Environment environment;

    @Test
    void testsRunWithoutWorkersButKeepProductionSettings() {
        assertThat(environment.getProperty("events.enabled")).isEqualTo("false");
        assertThat(context.containsBean("eventWorkers")).isFalse();
        assertThat(context.getBeansOfType(EventOutbox.class)).hasSize(1);

        assertThat(environment.getProperty("events.group")).isEqualTo("preference-service");
        assertThat(environment.getProperty("events.ignored.identity-events[0]")).isEqualTo("ProfileChanged");
        assertThat(environment.getProperty("server.port")).isEqualTo("8084");
        assertThat(environment.getProperty("spring.data.redis.timeout")).isEqualTo("2s");
        assertThat(context.getBean(EventSubscription.class)).satisfies(s -> {
            assertThat(s.stream()).isEqualTo("identity-events");
            assertThat(s.eventType()).isEqualTo("UserWithdrawn");
            assertThat(s.consumerName()).isEqualTo("preference-service.EVT-001");
            assertThat(s.selfManaged()).isTrue();
        });
    }

    @Test
    void productChangedStaysOffUntilRevisionsAreUnified() throws Exception {
        // 이벤트의 상품 판이 추천판과 다르면 모든 상품이 추천에서 빠지므로 운영 기본값은 꺼짐이다.
        var main = new YamlPropertySourceLoader().load("main", new FileSystemResource("src/main/resources/application.yml"))
                .get(0);
        assertThat(main.getProperty("events.product-changed.enabled")).hasToString("${PRODUCT_CHANGED_SUBSCRIBE_ENABLED:false}");
        assertThat(environment.getProperty("events.product-changed.enabled")).isEqualTo("false");
        assertThat(environment.getProperty("events.product-changed.stream")).isEqualTo("catalog-events");
        assertThat(environment.getProperty("events.product-changed.event-type")).isEqualTo("ProductChanged");
        assertThat(context.containsBean("productChangedSubscription")).isFalse();
        assertThat(context.containsBean("catalogIndexRestorer")).isFalse();
    }

    @Test
    void productionPublishesOnlyWithdrawalResult() throws Exception {
        var main = new YamlPropertySourceLoader().load("main", new FileSystemResource("src/main/resources/application.yml"))
                .get(0);
        assertThat(main.getProperty("events.enabled")).isNull(); // 모듈 기본값 true
        assertThat(((org.springframework.core.env.EnumerablePropertySource<?>) main).getPropertyNames())
                .filteredOn(name -> name.startsWith("events.outbox.streams."))
                .containsExactly("events.outbox.streams.WithdrawalProcessed");
        assertThat(main.getProperty("events.outbox.streams.WithdrawalProcessed")).hasToString("withdrawal-results");
    }
}
