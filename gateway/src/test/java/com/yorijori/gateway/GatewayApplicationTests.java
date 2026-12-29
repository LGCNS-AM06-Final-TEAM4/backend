package com.yorijori.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.security.AccessTokenKey;
import com.yorijori.common.security.TestJwtProperties;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.cloud.gateway.route.RouteDefinitionLocator;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@SpringBootTest(properties = "spring.cloud.config.enabled=false")
@ActiveProfiles("test")
class GatewayApplicationTests extends TestJwtProperties {

    private static final String SUBJECT = UUID.randomUUID().toString();
    private static final String PROTECTED_PATH = "/api/v1/users/me";
    private static final String USER_ID_HEADER = "X-User-Id";
    // 업스트림이 받은 Cookie 헤더를 응답으로 돌려주는 테스트용 헤더 (HeaderProbeFilter)
    private static final String PROBE_COOKIE_HEADER = "X-Probe-Cookie";

    @Autowired
    private ApplicationContext context;

    @Autowired
    private RouteDefinitionLocator routeDefinitionLocator;

    @Autowired
    private RouteLocator routeLocator;

    @Test
    void loadsAllSixServiceRoutes() {
        List<String> routeIds = routeDefinitionLocator.getRouteDefinitions()
                .map(RouteDefinition::getId)
                .collectList()
                .block();

        assertThat(routeIds).containsExactlyInAnyOrder(
                "identity-service",
                "catalog-service",
                "preference-service",
                "combination-service",
                "order-service",
                "community-service"
        );
    }

    // API 명세서 v1.0 '전체 목록' 탭의 외부 경로 예시
    @ParameterizedTest
    @CsvSource({
            "/api/v1/auth/oauth/google/login, identity-service",
            "/api/v1/users/me, identity-service",
            "/api/v1/products/search, catalog-service",
            "/api/v1/onboarding/options, preference-service",
            "/api/v1/allergens, preference-service",
            "/api/v1/preferences/me/seasonings, preference-service",
            "/api/v1/home/cards, preference-service",
            "/api/v1/wishes/1, preference-service",
            "/api/v1/seasonings, preference-service",
            "/api/v1/ai-shopping/requests, combination-service",
            "/api/v1/combinations/1/items, combination-service",
            "/api/v1/cart/items, order-service",
            "/api/v1/orders/1/reorder, order-service",
            "/api/v1/my-combinations, order-service",
            "/api/v1/feeds/1, community-service",
            "/api/v1/hashtags/popular, community-service"
    })
    void routesSpecPathToService(String path, String expectedRouteId) {
        assertThat(matchingRouteIds(path)).containsExactly(expectedRouteId);
    }

    // 옛 경로와 내부·관리 경로는 어떤 라우트에도 걸리면 안 된다
    @ParameterizedTest
    @ValueSource(strings = {
            "/api/auth/x",
            "/api/products/1",
            "/api/community/x",
            "/internal/v1/x",
            "/internal/v1/products/batch",
            "/internal/v2/catalog/recommendation-snapshot",
            "/actuator/x",
            "/actuator/health"
    })
    void doesNotRouteOldOrInternalPaths(String path) {
        assertThat(matchingRouteIds(path)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
            "POST, /api/v1/auth/oauth/google/login", "POST, /api/v1/auth/token/refresh"
    })
    void anonymousRoutesDiscardExternalUserIds(String method, String path) {
        client().method(HttpMethod.valueOf(method)).uri(path)
                .header("x-user-id", "external", "duplicate")
                .exchange()
                .expectStatus().isNoContent()
                .expectHeader().doesNotExist(USER_ID_HEADER);
    }

    @ParameterizedTest
    @CsvSource({
            "GET, /api/v1/users/me", "GET, /api/v1/products/search", "GET, /api/v1/products/%73earch",
            "GET, /api/v1/products/food-1", "GET, /api/v1/products/food-1/reviews",
            "GET, /api/v1/products/search/popular",
            "GET, /api/v1/feeds", "GET, /api/v1/feeds/feed-1", "GET, /api/v1/feeds/popular-combinations",
            "GET, /api/v1/feeds/search", "GET, /api/v1/feeds/search/autocomplete",
            "GET, /api/v1/hashtags/popular",
            "GET, /api/v1/feeds/me", "GET, /api/v1/feeds/shareable-combinations",
            "GET, /api/v1/products/search/autocomplete", "GET, /api/v1/products/search/recent-keywords",
            "GET, /api/v1/feeds/search/recent-keywords", "POST, /api/v1/feeds",
            "GET, /api/v1/combinations/health",
            "GET, /api/v1/combinations/1",
            "GET, /api/v1/auth/oauth/google/login", "GET, /api/v1/auth/token/refresh",
            "POST, /api/v1/auth/logout", "POST, /api/v1/auth/token/logout"
    })
    void protectedRoutesRejectExternalUserIdWithoutToken(String method, String path) {
        client().method(HttpMethod.valueOf(method)).uri(URI.create(path))
                .header("x-user-id", "external")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().valueEquals(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .expectHeader().contentTypeCompatibleWith("application/json")
                .expectBody().json("""
                        {"success":false,"data":null,"error":{"code":"%s","message":"%s"}}
                        """.formatted(CommonErrorCode.UNAUTHORIZED.code(), CommonErrorCode.UNAUTHORIZED.message()), JsonCompareMode.STRICT);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            PROTECTED_PATH,
            "/api/v1/products/food-1", "/api/v1/products/food-1/reviews", "/api/v1/products/search/popular",
            "/api/v1/feeds", "/api/v1/feeds/feed-1", "/api/v1/feeds/popular-combinations",
            "/api/v1/feeds/search", "/api/v1/feeds/search/autocomplete", "/api/v1/hashtags/popular"
    })
    void forwardsOnlyVerifiedSubject(String path) {
        String token = token(TEST_JWT_SECRET, SUBJECT, Instant.now().plusSeconds(60));
        client().get().uri(path).headers(headers -> headers.setBearerAuth(token))
                .header("x-user-id", "external", "duplicate")
                .exchange()
                .expectStatus().isNoContent()
                .expectHeader().valueEquals(USER_ID_HEADER, SUBJECT)
                .expectHeader().doesNotExist(HttpHeaders.AUTHORIZATION);
    }

    // 재발급은 access token이 만료된 뒤에 부르므로, 토큰이 없거나 만료·위조된 토큰이 붙어 있어도 막지 않고
    // refresh 쿠키는 그대로, Authorization과 외부 X-User-Id는 지운 채 identity로 넘긴다
    @Test
    void tokenRefreshPassesWithoutValidAccessTokenAndKeepsRefreshCookie() {
        String refreshCookie = "refresh_token=" + UUID.randomUUID();
        List<String> authorizations = List.of(
                "",
                "Bearer " + token(TEST_JWT_SECRET, SUBJECT, Instant.now().minusSeconds(1)),
                "Bearer " + token(UUID.randomUUID().toString(), SUBJECT, Instant.now().plusSeconds(60)),
                "Bearer malformed");
        for (String authorization : authorizations) {
            client().post().uri("/api/v1/auth/token/refresh")
                    .headers(headers -> {
                        if (!authorization.isEmpty()) {
                            headers.set(HttpHeaders.AUTHORIZATION, authorization);
                        }
                    })
                    .header(HttpHeaders.COOKIE, refreshCookie)
                    .header("x-user-id", "external")
                    .exchange()
                    .expectStatus().isNoContent()
                    .expectHeader().valueEquals(PROBE_COOKIE_HEADER, refreshCookie)
                    .expectHeader().doesNotExist(USER_ID_HEADER)
                    .expectHeader().doesNotExist(HttpHeaders.AUTHORIZATION);
        }
    }

    @Test
    void rejectsInvalidTokens() {
        Instant soon = Instant.now().plusSeconds(60);
        for (String value : List.of(
                "Bearer malformed",
                "Basic invalid",
                "Bearer " + token(UUID.randomUUID().toString(), SUBJECT, soon),
                "Bearer " + token(TEST_JWT_SECRET, SUBJECT, Instant.now().minusSeconds(1)),
                "Bearer " + token(TEST_JWT_SECRET, SUBJECT, null),
                "Bearer " + token(TEST_JWT_SECRET, null, soon),
                "Bearer " + token(TEST_JWT_SECRET, " ", soon))) {
            client().get().uri(PROTECTED_PATH).header(HttpHeaders.AUTHORIZATION, value)
                    .exchange().expectStatus().isUnauthorized()
                    .expectHeader().doesNotExist(USER_ID_HEADER);
        }
        String authorization = "Bearer " + token(TEST_JWT_SECRET, SUBJECT, soon);
        client().get().uri(PROTECTED_PATH).header(HttpHeaders.AUTHORIZATION, authorization, authorization)
                .exchange().expectStatus().isUnauthorized();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/products/food-1", "/api/v1/products/food-1/reviews", "/api/v1/products/search/popular",
            "/api/v1/feeds", "/api/v1/feeds/feed-1", "/api/v1/feeds/popular-combinations",
            "/api/v1/feeds/search", "/api/v1/feeds/search/autocomplete", "/api/v1/hashtags/popular",
            "/api/v1/feeds/me", "/api/v1/combinations/health"
    })
    void protectedHeadNeedsAccessToken(String path) {
        client().head().uri(path)
                .exchange().expectStatus().isUnauthorized()
                .expectHeader().valueEquals(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .expectBody().isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/products/food-1", "/api/v1/products/food-1/reviews", "/api/v1/products/search/popular",
            "/api/v1/feeds", "/api/v1/feeds/feed-1", "/api/v1/feeds/popular-combinations",
            "/api/v1/feeds/search", "/api/v1/feeds/search/autocomplete", "/api/v1/hashtags/popular"
    })
    void headWithAccessTokenForwardsVerifiedSubject(String path) {
        String token = token(TEST_JWT_SECRET, SUBJECT, Instant.now().plusSeconds(60));
        client().head().uri(path).headers(headers -> headers.setBearerAuth(token))
                .exchange()
                .expectStatus().isNoContent()
                .expectHeader().valueEquals(USER_ID_HEADER, SUBJECT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD"})
    void allowsCorsPreflight(String method) {
        String origin = "http://localhost:5173";
        client().options().uri("http://localhost:8080" + PROTECTED_PATH).header(HttpHeaders.ORIGIN, origin)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, method)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "Authorization")
                .exchange().expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, origin);
    }

    // 최근 검색어와 취향의 버전 헤더를 브라우저가 읽을 수 있어야 한다
    @Test
    void exposesVersionHeadersToAllowedOrigin() {
        String origin = "http://localhost:5173";
        String token = token(TEST_JWT_SECRET, SUBJECT, Instant.now().plusSeconds(60));
        HttpHeaders responseHeaders = client().get().uri("http://localhost:8080/api/v1/preferences/me")
                .headers(headers -> headers.setBearerAuth(token))
                .header(HttpHeaders.ORIGIN, origin)
                .exchange()
                .expectStatus().isNoContent()
                .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, origin)
                .returnResult(Void.class).getResponseHeaders();
        assertThat(responseHeaders.getAccessControlExposeHeaders())
                .contains(HttpHeaders.ETAG, "Preference-Profile-Version", "Preference-Epoch", "Applied-Pantry-Revision");
    }

    private WebTestClient client() {
        return WebTestClient.bindToApplicationContext(context).build();
    }

    private String token(String key, String subject, Instant expiresAt) {
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder().issuedAt(Instant.now().minusSeconds(120));
        if (subject != null) {
            claims.subject(subject);
        }
        if (expiresAt != null) {
            claims.expiresAt(expiresAt);
        }
        return NimbusJwtEncoder.withSecretKey(AccessTokenKey.fromSecret(key)).build()
                .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims.build()))
                .getTokenValue();
    }

    @TestConfiguration
    static class DownstreamProbe {

        @Bean
        GlobalFilter captureForwardedHeaders() {
            return new HeaderProbeFilter();
        }
    }

    private static class HeaderProbeFilter implements GlobalFilter, Ordered {

        @Override
        public int getOrder() {
            return 0;
        }

        @Override
        public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
            HttpHeaders requestHeaders = exchange.getRequest().getHeaders();
            HttpHeaders responseHeaders = exchange.getResponse().getHeaders();
            for (String name : List.of(USER_ID_HEADER, HttpHeaders.AUTHORIZATION)) {
                if (requestHeaders.containsHeader(name)) {
                    responseHeaders.addAll(name, requestHeaders.getOrEmpty(name));
                }
            }
            if (requestHeaders.containsHeader(HttpHeaders.COOKIE)) {
                responseHeaders.addAll(PROBE_COOKIE_HEADER, requestHeaders.getOrEmpty(HttpHeaders.COOKIE));
            }
            exchange.getResponse().setStatusCode(HttpStatus.NO_CONTENT);
            return exchange.getResponse().setComplete();
        }
    }

    private List<String> matchingRouteIds(String path) {
        return routeLocator.getRoutes()
                .filterWhen(route -> matches(route, path))
                .map(Route::getId)
                .collectList()
                .block();
    }

    private Mono<Boolean> matches(Route route, String path) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get(path).build());
        return Flux.from(route.getPredicate().apply(exchange)).next().defaultIfEmpty(false);
    }
}
