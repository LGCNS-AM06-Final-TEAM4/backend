package com.yorijori.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실제 포트로 띄운 gateway에 원본 경로 그대로(정규화 없이) HTTP 요청을 보내 PathGuardFilter를 확인한다.
 * HTTP 클라이언트 라이브러리는 '..'나 인코딩을 바꿀 수 있어서, 소켓으로 요청 줄을 직접 쓴다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class PathGuardFilterTests {

    @LocalServerPort
    private int port;

    // 이슈 #49 기준 우회 경로 + 대소문자 · 이중 인코딩 · 역슬래시 변형
    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/products/../../internal/v1/products/batch",
            "/api/v1/products/%2e%2e/%2e%2e/internal/x",
            "/api/v1/products/%2E%2E/%2E%2E/internal/x",
            "/api/v1/feeds/..%2F..%2Finternal/x",
            "/api/v1/feeds/..%2f..%2finternal/x",
            "/api/v1/home/../../actuator/env",
            "/api/v1/combinations/../../internal/x",
            "/api/v1/cart/..;/..;/internal/x",
            "/api/v1/products/%252e%252e/%252e%252e/internal/x",
            "/api/v1/products/..%5c..%5cinternal/x",
            "/api/v1/products/..\\..\\internal/x",
            "/api/v1/products/1;jsessionid=x",
            "/api/v1/products/./1",
            "/api/v1/products/%00",
            "/internal/v1/x",
            "/internal/v2/catalog/recommendation-snapshot",
            "/actuator/env",
            "/actuator/info",
            "/actuator/health/../env"
    })
    void rejectsBypassPathsWith400(String rawPath) throws IOException {
        assertThat(statusOf(rawPath)).isEqualTo(400);
    }

    @Test
    void allowsGatewayActuatorHealth() throws IOException {
        assertThat(statusOf("/actuator/health")).isEqualTo(200);
    }

    // health 하위(probe) 경로는 필터를 통과한다. probe 설정에 따라 200 또는 404
    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health/liveness", "/actuator/health/readiness"})
    void allowsGatewayActuatorHealthGroups(String rawPath) throws IOException {
        assertThat(statusOf(rawPath)).isNotEqualTo(400).isIn(200, 404);
    }

    @Test
    void rejectBodyUsesCommonErrorFormat() throws IOException {
        Response response = send("/api/v1/combinations/../../internal/x");

        assertThat(response.status()).isEqualTo(400);
        assertThat(response.headers().toLowerCase()).contains("content-type: application/json");
        Map<String, Object> body = JsonMapper.builder().build().readValue(response.body(), Map.class);
        assertThat(body).containsOnlyKeys("success", "data", "error");
        assertThat(body).containsEntry("success", false).containsEntry("data", null);
        assertThat(body.get("error")).isEqualTo(Map.of("code", "COMMON_400", "message", "허용되지 않는 요청 경로예요"));
    }

    // API 명세서 v1.0 정상 경로는 필터를 지나 라우팅된다 (테스트에는 서비스가 없어서 400이 아닌 5xx가 난다)
    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/auth/oauth/google/login",
            "/api/v1/users/me",
            "/api/v1/products/search",
            "/api/v1/onboarding/options",
            "/api/v1/allergens",
            "/api/v1/preferences/me/seasonings",
            "/api/v1/home/cards",
            "/api/v1/wishes/1",
            "/api/v1/seasonings",
            "/api/v1/ai-shopping/requests",
            "/api/v1/combinations/1/items",
            "/api/v1/cart/items",
            "/api/v1/orders/1/reorder",
            "/api/v1/my-combinations",
            "/api/v1/feeds/1",
            "/api/v1/hashtags/popular"
    })
    void passesSpecPathsToRouting(String rawPath) throws IOException {
        assertThat(statusOf(rawPath)).isNotEqualTo(400).isGreaterThanOrEqualTo(500);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/products/search",
            "/api/v1/feeds/1",
            "/api/v1/products/%ED%95%9C%EA%B8%80",
            "/api/v1/products/a.b",
            "/api/v1/products/..x",
            "/actuator/health",
            "/actuator/health/liveness",
            "/actuator/health/readiness"
    })
    void rejectReasonIsEmptyForNormalPaths(String rawPath) {
        assertThat(PathGuardFilter.rejectReason(rawPath)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/INTERNAL/v1/x",
            "/api/v1/products/%2",
            "/api/v1/products/%zz",
            "/actuator",
            "/actuator/healthx",
            "/actuator/health/../env",
            "/actuator/health/%2e%2e/env",
            "/actuator/health;/../env"
    })
    void rejectReasonIsPresentForEdgeCases(String rawPath) {
        assertThat(PathGuardFilter.rejectReason(rawPath)).isPresent();
    }

    private int statusOf(String rawPath) throws IOException {
        return send(rawPath).status();
    }

    private record Response(int status, String headers, String body) {
    }

    /** 요청 줄을 그대로 보내고 응답을 읽는다 (Connection: close라 끝까지 읽으면 응답 전체). */
    private Response send(String rawPath) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            String request = "GET " + rawPath + " HTTP/1.1\r\n"
                    + "Host: localhost:" + port + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            int split = raw.indexOf("\r\n\r\n");
            String head = split < 0 ? raw : raw.substring(0, split);
            String body = split < 0 ? "" : raw.substring(split + 4);
            // "HTTP/1.1 400 Bad Request"
            int status = Integer.parseInt(head.split(" ")[1]);
            return new Response(status, head, body);
        }
    }
}
