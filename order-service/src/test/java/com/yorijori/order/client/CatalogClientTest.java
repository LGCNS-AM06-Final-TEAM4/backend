package com.yorijori.order.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.order.domain.OrderErrorCode;
import feign.Feign;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.cloud.openfeign.support.SpringMvcContract;

/**
 * #147: 상품 조회 때 X-Internal-Key가 실제 HTTP 요청에 실려 나가는지, 키 값이 로그·예외에 남지 않는지 확인한다.
 * Spring 컨텍스트 없이 CatalogApi의 Spring MVC 어노테이션을 그대로 읽는 Feign 클라이언트로 가짜 상품 서버를 부른다.
 */
@ExtendWith(OutputCaptureExtension.class)
class CatalogClientTest {

    private static final String KEY = "test-only-internal-key-7f3a";

    private HttpServer server;
    private final List<List<String>> receivedKeys = new CopyOnWriteArrayList<>();
    private volatile int status = 200;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/internal/v1/products/batch", exchange -> {
            List<String> keys = exchange.getRequestHeaders().get(CatalogApi.INTERNAL_KEY_HEADER);
            receivedKeys.add(keys == null ? List.of() : List.copyOf(keys));
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    /** 요청 본문은 헤더 확인과 상관없어 고정값을 쓰고, 응답은 '상품 없음'으로 해석한다. */
    private CatalogApi api() {
        return Feign.builder()
                .contract(new SpringMvcContract())
                .encoder((object, bodyType, template) -> template.body("{\"productIds\":[]}"))
                .decoder((response, type) -> ApiResponse.ok(new CatalogApi.BatchResponse(List.of(), List.of())))
                .target(CatalogApi.class, "http://localhost:" + server.getAddress().getPort());
    }

    @Test
    void 상품을_조회할_때_내부_키를_헤더로_한_번_보낸다() {
        new CatalogClient(api(), KEY).findMany(List.of("5006021"));

        assertThat(receivedKeys).containsExactly(List.of(KEY));
    }

    @Test
    void 이백개가_넘어_나눠_부를_때도_매번_키를_보낸다() {
        List<String> ids = java.util.stream.IntStream.range(0, 201).mapToObj(String::valueOf).toList();

        new CatalogClient(api(), KEY).findMany(ids);

        assertThat(receivedKeys).hasSize(2).allSatisfy(keys -> assertThat(keys).containsExactly(KEY));
    }

    @Test
    void 키가_거절되면_503이고_키_값은_예외와_로그에_남지_않는다(CapturedOutput output) {
        status = 401;
        CatalogClient client = new CatalogClient(api(), KEY);

        assertThatThrownBy(() -> client.findOne("5006021"))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> {
                    assertThat(((BusinessException) e).getErrorCode()).isEqualTo(OrderErrorCode.SERVICE_UNAVAILABLE);
                    for (Throwable t = e; t != null; t = t.getCause()) {
                        assertThat(String.valueOf(t.getMessage())).doesNotContain(KEY);
                    }
                });
        assertThat(receivedKeys).hasSize(1); // 401은 재시도하지 않는다
        assertThat(output.getAll()).doesNotContain(KEY);
    }

    @Test
    void 키가_비어_있으면_기동_때_경고만_남긴다(CapturedOutput output) {
        new CatalogClient(api(), "");

        assertThat(output.getAll()).contains("INTERNAL_API_KEY가 비어 있어요");
    }
}
