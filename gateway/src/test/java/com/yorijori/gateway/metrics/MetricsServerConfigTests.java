package com.yorijori.gateway.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import reactor.netty.DisposableServer;

class MetricsServerConfigTests {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(PrometheusMeterRegistry.class, () -> new PrometheusMeterRegistry(PrometheusConfig.DEFAULT))
            .withUserConfiguration(MetricsServerConfig.class);

    @Test
    void staysClosedWithoutPort() {
        runner.run(context -> assertThat(context).doesNotHaveBean(DisposableServer.class));
    }

    @Test
    void servesOnlyMetrics() {
        runner.withPropertyValues("gateway.metrics.port=0").run(context -> {
            context.getBean(PrometheusMeterRegistry.class).counter("sample.requests").increment();
            int port = context.getBean(DisposableServer.class).port();

            HttpResponse<String> metrics = get(port, "/actuator/prometheus");
            assertThat(metrics.statusCode()).isEqualTo(200);
            assertThat(metrics.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type).startsWith("text/plain"));
            assertThat(metrics.body()).contains("sample_requests_total 1.0");
            assertThat(get(port, "/actuator/env").statusCode()).isEqualTo(404);
            assertThat(get(port, "/api/v1/products/1").statusCode()).isEqualTo(404);
        });
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }
}
