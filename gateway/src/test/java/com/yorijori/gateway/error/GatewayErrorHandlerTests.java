package com.yorijori.gateway.error;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.security.AccessTokenKey;
import com.yorijori.common.security.TestJwtProperties;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.DefaultNameResolver;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.netty.channel.AbortedException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 실제 포트로 띄운 gateway와 가짜 서비스로, gateway가 직접 만드는 오류 응답과 서비스가 보낸 오류를 확인한다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.cloud.gateway.server.webflux.httpclient.connect-timeout=500",
        "spring.cloud.gateway.server.webflux.httpclient.response-timeout=1s"
})
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class GatewayErrorHandlerTests extends TestJwtProperties {

    private static final String ALLOWED_ORIGIN = "http://localhost:5173";
    private static final String FAIL_HEADER = "X-Test-Fail";
    private static final String SECRET = "secret-" + UUID.randomUUID();

    // 라우트마다 다른 연결 상태를 만든다. identity는 등록된 인스턴스가 없다
    private static final String NOT_REGISTERED = "/api/v1/users/me";
    private static final String REFUSED = "/api/v1/feeds/1";
    private static final String REFUSED_BY_LOAD_BALANCER = "/api/v1/cart/items";
    private static final String UNKNOWN_HOST = "/api/v1/combinations/1";
    private static final String CONNECT_TIMEOUT = "/api/v1/home/cards";

    private static final int CLOSED_PORT = closedPort();
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();
    private static final HttpServer SERVICE = startService();

    @LocalServerPort
    private int port;

    @Autowired
    private GatewayErrorHandler handler;

    private final HttpClient client = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        registry.add("CATALOG_SERVICE_URI", () -> "http://127.0.0.1:" + SERVICE.getAddress().getPort());
        registry.add("COMMUNITY_SERVICE_URI", () -> "http://127.0.0.1:" + CLOSED_PORT);
        registry.add("COMBINATION_SERVICE_URI", () -> "http://no-such-host.invalid:8085");
        registry.add("PREFERENCE_SERVICE_URI", () -> "http://192.0.2.1:81"); // 문서용으로 비워 둔 주소
        registry.add("spring.cloud.discovery.client.simple.instances.order-service[0].uri",
                () -> "http://127.0.0.1:" + CLOSED_PORT);
    }

    @AfterAll
    static void stop() {
        SERVICE.stop(0);
        EXECUTOR.shutdownNow();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            NOT_REGISTERED, REFUSED, REFUSED_BY_LOAD_BALANCER, UNKNOWN_HOST, CONNECT_TIMEOUT,
            "/api/v1/products/close", "/api/v1/products/headers-only"
    })
    void unreachableServiceIs503(String path, CapturedOutput output) throws Exception {
        HttpResponse<String> response = get(path);

        assertCommonError(response, CommonErrorCode.SERVICE_UNAVAILABLE);
        assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).contains(ALLOWED_ORIGIN);
        // 헤더만 받고 끊긴 서비스의 헤더는 남기지 않는다
        assertThat(response.headers().map()).doesNotContainKeys("etag", "set-cookie");
        assertThat(output).contains("request failed: requestId=");
        assertNoSensitiveLog(output, path);
    }

    @Test
    void unknownPathIs404AndReadableByAllowedOrigin(CapturedOutput output) throws Exception {
        HttpResponse<String> response = get("/api/v1/nothing");

        assertCommonError(response, CommonErrorCode.ENDPOINT_NOT_FOUND);
        assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).contains(ALLOWED_ORIGIN);
        assertThat(response.headers().firstValue("Access-Control-Allow-Credentials")).contains("true");
        assertNoSensitiveLog(output, "/api/v1/nothing");
    }

    @Test
    void unknownPathGivesNoCorsHeaderToOtherOrigin() throws Exception {
        HttpResponse<String> response = send(request("/api/v1/nothing").setHeader("Origin", "http://evil.example"));

        assertCommonError(response, CommonErrorCode.ENDPOINT_NOT_FOUND);
        assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
    }

    @Test
    void wrongMethodKeeps405AndAllowHeader() throws Exception {
        HttpResponse<String> response = send(request("/actuator/health").POST(HttpRequest.BodyPublishers.noBody()));

        assertCommonError(response, CommonErrorCode.METHOD_NOT_ALLOWED);
        assertThat(response.headers().firstValue("Allow")).contains("GET");
    }

    // 맞는 공통 코드가 없는 상태는 Spring 기본 응답을 그대로 둔다. 프론트는 HTTP_504로 읽는다
    @Test
    void statusWithoutCommonCodeKeepsStatusAndDefaultBody(CapturedOutput output) throws Exception {
        HttpResponse<String> response = get("/api/v1/products/slow");

        assertThat(response.statusCode()).isEqualTo(504);
        JsonNode body = JsonMapper.builder().build().readTree(response.body());
        assertThat(body.path("status").asInt()).isEqualTo(504);
        assertThat(body.has("success")).isFalse();
        assertNoSensitiveLog(output, "/api/v1/products/slow");
    }

    @Test
    void unexpectedErrorIs500AndLogsWhereItHappenedWithoutMessage(CapturedOutput output) throws Exception {
        HttpResponse<String> response = send(request("/api/v1/products/ok").header(FAIL_HEADER, "true"));

        assertCommonError(response, CommonErrorCode.INTERNAL_ERROR);
        assertThat(output).contains("unexpected error: requestId=", "route=catalog-service",
                "java.lang.IllegalStateException", "Caused by: java.lang.IllegalArgumentException",
                "at " + FailingFilter.class.getName());
        assertNoSensitiveLog(output, "/api/v1/products/ok");
    }

    @Test
    void errorIsJsonEvenIfClientAsksHtmlAndHeadHasNoBody() throws Exception {
        assertCommonError(send(request(NOT_REGISTERED).header("Accept", "text/html")), CommonErrorCode.SERVICE_UNAVAILABLE);

        HttpResponse<String> head = send(request(NOT_REGISTERED).method("HEAD", HttpRequest.BodyPublishers.noBody()));
        assertThat(head.statusCode()).isEqualTo(503);
        assertThat(head.body()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
            "400, application/json, {\"success\":false}", "404, application/json, {\"error\":{\"code\":\"PRODUCT_NOT_FOUND\"}}",
            "405, application/json, {}", "409, application/json, {\"detail\":\"x\"}",
            "500, text/plain, boom", "502, text/html, <h1>x</h1>", "503, application/json, {\"error\":{\"code\":\"NOT_READY\"}}"
    })
    void errorFromServicePassesUnchanged(int status, String contentType, String body) throws Exception {
        HttpResponse<String> response = send(request("/api/v1/products/echo")
                .header("X-Status", String.valueOf(status)).header("X-Type", contentType).header("X-Body", body));

        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).contains(contentType);
        assertThat(response.headers().firstValue("ETag")).contains("\"3\"");
        assertThat(response.body()).isEqualTo(body);
    }

    @Test
    void doesNotAppendErrorToResponseAlreadySent(CapturedOutput output) throws Exception {
        HttpResponse<InputStream> response = client.send(request("/api/v1/products/partial").build(),
                HttpResponse.BodyHandlers.ofInputStream());
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        boolean cutOff = false;
        try (InputStream in = response.body()) {
            for (int b = in.read(); b >= 0; b = in.read()) {
                received.write(b);
            }
        } catch (IOException e) {
            cutOff = true;
        }

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(received.toString(StandardCharsets.UTF_8)).isEqualTo("partial");
        assertThat(cutOff).as("끝까지 받은 것으로 알면 안 된다").isTrue();
        assertThat(output).contains("committed=true");
        assertNoSensitiveLog(output, "/api/v1/products/partial");
    }

    // 요청을 보내는 도중에 끊기면 IOException이 아니라 AbortedException이 올 수 있다
    @Test
    void brokenConnectionIs503OnlyAfterRouting() {
        MockServerWebExchange routed = MockServerWebExchange.from(MockServerHttpRequest.get("/x"));
        routed.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR,
                Route.async().id("x").uri("http://x")
                        .predicate(exchange -> true).build());
        handler.handle(routed, AbortedException.beforeSend()).block();
        assertThat(routed.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        MockServerWebExchange notRouted = MockServerWebExchange.from(MockServerHttpRequest.get("/x"));
        handler.handle(notRouted, new IOException()).block();
        assertThat(notRouted.getResponse().getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    }

    private static void assertCommonError(HttpResponse<String> response, CommonErrorCode expected) {
        assertThat(response.statusCode()).isEqualTo(expected.status());
        assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
        assertThat(response.body()).isEqualTo("{\"success\":false,\"data\":null,\"error\":{\"code\":\"%s\",\"message\":\"%s\"}}"
                .formatted(expected.code(), expected.message()));
    }

    private static void assertNoSensitiveLog(CapturedOutput output, String path) {
        assertThat(output).doesNotContain(SECRET, path, "Bearer", "no-such-host", "192.0.2.1", "127.0.0.1");
    }

    private HttpResponse<String> get(String path) throws Exception {
        return send(request(path));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path + "?q=" + SECRET))
                .version(HttpClient.Version.HTTP_1_1)
                .header("Authorization", "Bearer " + token())
                .header("Origin", ALLOWED_ORIGIN);
    }

    private static String token() {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().subject(UUID.randomUUID().toString())
                .issuedAt(now.minusSeconds(10)).expiresAt(now.plusSeconds(60)).build();
        return NimbusJwtEncoder.withSecretKey(AccessTokenKey.fromSecret(TEST_JWT_SECRET)).build()
                .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    private static int closedPort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static HttpServer startService() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(EXECUTOR);
            server.createContext("/", GatewayErrorHandlerTests::respond);
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        exchange.getResponseHeaders().set("ETag", "\"3\"");
        exchange.getResponseHeaders().set("Set-Cookie", "service=1");
        switch (path.substring(path.lastIndexOf('/') + 1)) {
            case "echo" -> {
                byte[] body = exchange.getRequestHeaders().getFirst("X-Body").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", exchange.getRequestHeaders().getFirst("X-Type"));
                exchange.sendResponseHeaders(Integer.parseInt(exchange.getRequestHeaders().getFirst("X-Status")), body.length);
                exchange.getResponseBody().write(body);
            }
            case "headers-only" -> {
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().flush();
                pause(200);
            }
            case "partial" -> {
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().write("partial".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                pause(300);
            }
            case "slow" -> pause(2_000);
            default -> {
                // 응답 없이 연결을 끊는다
            }
        }
        exchange.close();
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @TestConfiguration
    static class Config {

        @Bean
        GlobalFilter failingFilter() {
            return new FailingFilter();
        }

        @Bean
        HttpClientCustomizer localResolver() {
            return client -> client.resolver(new LocalResolverGroup());
        }
    }

    /** 없는 호스트를 외부 DNS에 묻지 않고 바로 실패시킨다. DNS 답이 늦으면 응답 제한 시간에 먼저 걸려 504가 된다. */
    private static class LocalResolverGroup extends AddressResolverGroup<InetSocketAddress> {

        @Override
        protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
            return new DefaultNameResolver(executor) {
                @Override
                protected void doResolveAll(String host, Promise<List<InetAddress>> promise) throws Exception {
                    if (host.endsWith(".invalid")) {
                        promise.setFailure(new UnknownHostException(host));
                    } else {
                        super.doResolveAll(host, promise);
                    }
                }
            }.asAddressResolver();
        }
    }

    private static class FailingFilter implements GlobalFilter {

        @Override
        public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
            if (exchange.getRequest().getHeaders().containsHeader(FAIL_HEADER)) {
                throw new IllegalStateException(SECRET, new IllegalArgumentException("http://127.0.0.1/" + SECRET));
            }
            return chain.filter(exchange);
        }
    }
}
