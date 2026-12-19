package com.yorijori.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.cloud.gateway.route.RouteDefinitionLocator;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.context.ActiveProfiles;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@SpringBootTest
@ActiveProfiles("test")
class GatewayApplicationTests {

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
