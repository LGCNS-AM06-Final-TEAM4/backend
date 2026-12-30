package com.yorijori.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import com.yorijori.common.security.AccessTokenKey;
import com.yorijori.common.security.TestJwtProperties;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 실제 포트로 띄운 gateway와, 받은 바이트 수를 돌려주는 가짜 서비스로 확인한다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class RequestSizeFilterTests extends TestJwtProperties {

    private static final int MB = 1024 * 1024;
    private static final String TOO_LARGE =
            "{\"success\":false,\"data\":null,\"error\":{\"code\":\"PAYLOAD_TOO_LARGE\",\"message\":\"보낸 내용이 너무 큽니다.\"}}";

    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();
    private static final AtomicLong SERVICE_CALLS = new AtomicLong();
    private static final AtomicLong SERVICE_BYTES = new AtomicLong();
    private static final HttpServer SERVICE = startService();

    @LocalServerPort
    private int port;

    private final HttpClient client = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        for (String service : new String[] {"IDENTITY", "COMBINATION", "ORDER"}) {
            registry.add(service + "_SERVICE_URI", () -> "http://127.0.0.1:" + SERVICE.getAddress().getPort());
        }
    }

    @BeforeEach
    void reset() {
        SERVICE_CALLS.set(0);
        SERVICE_BYTES.set(0);
    }

    @AfterAll
    static void stop() {
        SERVICE.stop(0);
        EXECUTOR.shutdownNow();
    }

    // 한도까지는 그대로 지나가고, 1바이트라도 넘으면 413이다. 사진과 음성은 그 메서드와 경로에서만 크게 연다
    @ParameterizedTest
    @CsvSource({
            "POST, /api/v1/cart/items, 1", "PATCH, /api/v1/users/me, 7", "POST, /api/v1/ai-shopping/transcriptions, 9",
            "POST, /api/v1/users/me, 1", "PATCH, /api/v1/users/me/, 1", "PATCH, /api/v1/ai-shopping/transcriptions, 1",
            "POST, /api/v1/ai-shopping/transcriptions/x, 1", "PUT, /api/v1/combinations/1, 1"
    })
    void limitsBodyByPath(String method, String path, int limitMb) throws Exception {
        int limit = limitMb * MB;
        for (boolean withLength : new boolean[] {true, false}) {
            reset();
            HttpResponse<String> allowed = send(method, path, body(limit, withLength));
            assertThat(allowed.statusCode()).isEqualTo(200);
            assertThat(allowed.body()).isEqualTo(String.valueOf(limit));

            assertTooLarge(send(method, path, body(limit + 1, withLength)));
        }
    }

    @Test
    void declaredLargeBodyIsRejectedWithoutCallingService() throws Exception {
        assertTooLarge(send("POST", "/api/v1/cart/items", body(MB + 1, true)));

        assertThat(SERVICE_CALLS).hasValue(0);
    }

    // 길이를 적지 않은 요청은 끝까지 받지 않고 한도에서 멈춘다
    @Test
    void undeclaredLargeBodyStopsAtLimit() throws Exception {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST /api/v1/cart/items HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer " + token()
                    + "\r\nTransfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            byte[] chunk = ("10000\r\n" + "a".repeat(0x10000) + "\r\n").getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < 17; i++) { // 1MB + 64KB. 끝을 알리지 않고 기다린다
                out.write(chunk);
            }
            out.flush();
            byte[] status = socket.getInputStream().readNBytes(12);

            assertThat(new String(status, StandardCharsets.US_ASCII)).isEqualTo("HTTP/1.1 413");
        }
        assertThat(SERVICE_BYTES.get()).isLessThanOrEqualTo(MB);
    }

    @Test
    void requestWithoutBodyPasses() throws Exception {
        assertThat(send("GET", "/api/v1/cart/items", BodyPublishers.noBody()).statusCode()).isEqualTo(200);
        assertThat(send("DELETE", "/api/v1/cart/items", BodyPublishers.noBody()).statusCode()).isEqualTo(200);
    }

    @Test
    void anonymousRequestIs401EvenIfLarge() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/cart/items"))
                .POST(body(MB + 1, true)).build();

        assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
    }

    private static void assertTooLarge(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
        assertThat(response.body()).isEqualTo(TOO_LARGE);
    }

    private static BodyPublisher body(int size, boolean withLength) {
        byte[] bytes = new byte[size];
        return withLength ? BodyPublishers.ofByteArray(bytes)
                : BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes));
    }

    private HttpResponse<String> send(String method, String path, BodyPublisher body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .version(HttpClient.Version.HTTP_1_1)
                .header("Authorization", "Bearer " + token())
                .method(method, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String token() {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().subject(UUID.randomUUID().toString())
                .issuedAt(now.minusSeconds(10)).expiresAt(now.plusSeconds(60)).build();
        return NimbusJwtEncoder.withSecretKey(AccessTokenKey.fromSecret(TEST_JWT_SECRET)).build()
                .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    private static HttpServer startService() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(EXECUTOR);
            server.createContext("/", exchange -> {
                SERVICE_CALLS.incrementAndGet();
                long received = 0;
                byte[] buffer = new byte[8192];
                try (InputStream in = exchange.getRequestBody()) {
                    for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                        received += n;
                        SERVICE_BYTES.addAndGet(n);
                    }
                }
                byte[] answer = String.valueOf(received).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, answer.length);
                exchange.getResponseBody().write(answer);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
