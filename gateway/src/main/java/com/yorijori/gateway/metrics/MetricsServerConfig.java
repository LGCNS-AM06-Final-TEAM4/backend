package com.yorijori.gateway.metrics;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/**
 * Prometheus가 gateway의 지표를 읽는 전용 포트. 환경변수 GATEWAY_METRICS_PORT를 넣었을 때만 열린다.
 *
 * <p>8080의 /actuator는 PathGuardFilter가 health만 빼고 막는다. management.server.port로 포트를 나눠도 그 필터가 똑같이 막고,
 * ALB와 컨테이너 헬스체크가 보는 8080의 /actuator/health까지 옮겨 가서 쓸 수 없다. 그래서 차단은 그대로 두고 포트만 따로 연다.
 * 이 포트는 ALB에 연결하지 않아 밖에서 닿지 않는다.
 */
@Configuration
@ConditionalOnProperty("gateway.metrics.port")
public class MetricsServerConfig {

    static final String PATH = "/actuator/prometheus";

    @Bean(destroyMethod = "disposeNow")
    DisposableServer metricsServer(@Value("${gateway.metrics.port}") int port, PrometheusMeterRegistry registry) {
        return HttpServer.create()
                .port(port)
                .route(routes -> routes.get(PATH, (request, response) -> response
                        .header("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
                        .sendString(Mono.fromSupplier(registry::scrape))))
                .bindNow();
    }
}
