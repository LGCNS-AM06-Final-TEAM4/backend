package com.yorijori.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Date;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AuthenticationFilterTest {

    private static final String SECRET = "gateway-test-secret-of-at-least-32-bytes";
    private static final String USER_ID_HEADER = "X-User-Id";
    private static final AtomicReference<Headers> RECEIVED = new AtomicReference<>();
    private static final HttpServer DOWNSTREAM = startDownstream();

    @LocalServerPort
    private int port;
    private WebTestClient client;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.auth.jwt-secret", () -> SECRET);
        String uri = "http://localhost:" + DOWNSTREAM.getAddress().getPort();
        for (String service : new String[] {"IDENTITY", "CATALOG", "PREFERENCE", "COMBINATION", "ORDER", "COMMUNITY"}) {
            registry.add(service + "_SERVICE_URI", () -> uri);
        }
    }

    @BeforeEach
    void setUp() {
        RECEIVED.set(null);
        client = WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
    }

    @AfterAll
    static void stopDownstream() {
        DOWNSTREAM.stop(0);
    }

    @Test
    void validTokenPassesUserIdAndReplacesForgedHeader() {
        client.get().uri("/api/v1/orders")
                .header("Authorization", "Bearer " + token("user-1", SECRET, 600))
                .header(USER_ID_HEADER, "victim")
                .exchange().expectStatus().isOk();

        assertThat(RECEIVED.get().get(USER_ID_HEADER)).containsExactly("user-1");
    }

    @Test
    void forgedUserIdHeaderAloneIsRejected() {
        client.get().uri("/api/v1/orders").header(USER_ID_HEADER, "victim")
                .exchange().expectStatus().isUnauthorized();
        assertThat(RECEIVED.get()).isNull();
    }

    @Test
    void forgedUserIdHeaderIsRemovedOnPublicPath() {
        client.get().uri("/api/v1/feeds/1").header(USER_ID_HEADER, "victim")
                .exchange().expectStatus().isOk();
        assertThat(RECEIVED.get().get(USER_ID_HEADER)).isNull();
    }

    @Test
    void publicPathWithTokenPassesUserId() {
        client.get().uri("/api/v1/feeds/1").header("Authorization", "Bearer " + token("user-1", SECRET, 600))
                .exchange().expectStatus().isOk();
        assertThat(RECEIVED.get().get(USER_ID_HEADER)).containsExactly("user-1");
    }

    @Test
    void missingTokenReturnsCommonErrorFormat() {
        client.get().uri("/api/v1/orders").exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().contentTypeCompatibleWith("application/json")
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.data").isEmpty()
                .jsonPath("$.error.code").isEqualTo("COMMON_401")
                .jsonPath("$.error.message").isNotEmpty()
                .jsonPath("$.timestamp").doesNotExist();
    }

    @Test
    void invalidTokensAreRejectedEvenOnPublicPath() {
        String expired = token("user-1", SECRET, -600);
        String wrongKey = token("user-1", "another-secret-that-is-32-bytes-long", 600);
        String noSubject = token(null, SECRET, 600);
        for (String authorization : new String[] {"Bearer " + expired, "Bearer " + wrongKey, "Bearer " + noSubject,
                "Bearer broken", "Bearer ", "Basic abc"}) {
            client.get().uri("/api/v1/orders").header("Authorization", authorization)
                    .exchange().expectStatus().isUnauthorized();
            client.get().uri("/api/v1/feeds/1").header("Authorization", authorization)
                    .exchange().expectStatus().isUnauthorized();
        }
        assertThat(RECEIVED.get()).isNull();
    }

    @Test
    void refreshIgnoresExpiredAccessToken() {
        client.post().uri("/api/v1/auth/token/refresh")
                .header("Authorization", "Bearer " + token("user-1", SECRET, -600))
                .exchange().expectStatus().isOk();
        assertThat(RECEIVED.get().get(USER_ID_HEADER)).isNull();
    }

    // API 명세서 v1.0에서 인증이 '비로그인 허용'인 API
    @ParameterizedTest
    @CsvSource({
            "POST, /api/v1/auth/oauth/GOOGLE/login",
            "POST, /api/v1/auth/token/refresh",
            "GET, /api/v1/products/1",
            "GET, /api/v1/products/1/reviews",
            "GET, /api/v1/products/search/popular",
            "GET, /api/v1/feeds",
            "GET, /api/v1/feeds/1",
            "GET, /api/v1/feeds/popular-combinations",
            "GET, /api/v1/feeds/search",
            "GET, /api/v1/feeds/search/autocomplete",
            "GET, /api/v1/hashtags/popular"
    })
    void publicApisNeedNoToken(String method, String path) {
        client.method(HttpMethod.valueOf(method)).uri(path).exchange().expectStatus().isOk();
    }

    // 공개 경로와 모양이 비슷하지만 로그인이 필요한 API
    @ParameterizedTest
    @CsvSource({
            "GET, /api/v1/products/search",
            "GET, /api/v1/products/search/autocomplete",
            "GET, /api/v1/products/search/recent-keywords",
            "POST, /api/v1/products/search/selections",
            "GET, /api/v1/feeds/me",
            "GET, /api/v1/feeds/%6de",
            "GET, /api/v1/feeds/me/activity",
            "GET, /api/v1/feeds/shareable-combinations",
            "GET, /api/v1/feeds/search/recent-keywords",
            "GET, /api/v1/hashtags/recommended",
            "POST, /api/v1/feeds",
            "PUT, /api/v1/feeds/1/like",
            "GET, /api/v1/users/me"
    })
    void loginApisNeedToken(String method, String path) {
        client.method(HttpMethod.valueOf(method)).uri(java.net.URI.create("http://localhost:" + port + path))
                .exchange().expectStatus().isUnauthorized();
    }

    @Test
    void corsPreflightNeedsNoToken() {
        client.options().uri("/api/v1/orders")
                .header("Origin", "http://localhost:5173")
                .header("Access-Control-Request-Method", "GET")
                .exchange().expectStatus().isOk()
                .expectHeader().valueEquals("Access-Control-Allow-Origin", "http://localhost:5173");
    }

    private static String token(String subject, String secret, long expiresInSeconds) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                    .subject(subject)
                    .expirationTime(Date.from(Instant.now().plusSeconds(expiresInSeconds)))
                    .build());
            jwt.sign(new MACSigner(secret));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpServer startDownstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/", exchange -> {
                RECEIVED.set(exchange.getRequestHeaders());
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
