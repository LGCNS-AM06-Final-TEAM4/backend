package com.yorijori.gateway.docs;

import com.yorijori.gateway.filter.PublicApiPaths;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springdoc.core.properties.AbstractSwaggerUiConfigProperties.SwaggerUrl;
import org.springdoc.core.properties.SwaggerUiConfigProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.cloud.client.loadbalancer.reactive.ReactorLoadBalancerExchangeFilterFunction;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.PathContainer;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 통합 Swagger 화면이 읽는 서비스별 API 설명. SWAGGER_ENABLED=true일 때만 만들어진다.
 *
 * <p>Gateway 라우트로 만들지 않아서 로그인 확인 필터에 문서용 예외를 둘 필요가 없다.
 * 서비스가 준 설명에서 외부 경로(/api/)만 남기고, 화면의 "실행"이 Gateway로 나가도록 서버 주소를 바꾼다.
 * 토큰은 Gateway가 확인하므로 access token 입력칸도 서비스가 아니라 여기서 넣는다.
 * 화면에서 사람이 적을 필요가 없는 서버용 헤더의 입력칸은 뺀다.
 */
@RestController
@ConditionalOnBooleanProperty("springdoc.api-docs.enabled")
class ApiDocsController {

    private static final Logger log = LoggerFactory.getLogger(ApiDocsController.class);
    private static final String DOCS_PATH = "/v3/api-docs";
    private static final String FASTAPI_SERVICE = "combination-service";
    private static final String FASTAPI_DOCS_PATH = "/openapi.json";
    private static final String PUBLIC_PATH_PREFIX = "/api/";
    // 모든 서비스에 같은 이름을 써야 화면에서 서비스를 바꿔도 넣은 토큰이 이어진다
    private static final String ACCESS_TOKEN = "accessToken";
    // X-User-Id는 Gateway가 토큰을 보고 넣고, X-Internal-Key는 이 화면에 없는 내부 API에만 쓴다
    private static final List<String> SERVER_HEADERS = List.of("X-User-Id", "X-Internal-Key");
    private static final int MAX_DOCS_BYTES = 5 * 1024 * 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final Map<String, URI> services = new LinkedHashMap<>();
    private final WebClient direct;
    private final WebClient loadBalanced;

    ApiDocsController(GatewayProperties gateway, SwaggerUiConfigProperties ui,
                      ReactorLoadBalancerExchangeFilterFunction loadBalancer) {
        Set<SwaggerUrl> urls = new LinkedHashSet<>();
        gateway.getRoutes().forEach(route -> {
            services.put(route.getId(), route.getUri());
            urls.add(new SwaggerUrl(route.getId(), DOCS_PATH + "/" + route.getId(), null));
        });
        ui.setUrls(urls);
        this.direct = WebClient.builder().codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(MAX_DOCS_BYTES)).build();
        this.loadBalanced = direct.mutate().filter(loadBalancer).build();
    }

    @GetMapping(DOCS_PATH + "/{service}")
    Mono<ObjectNode> apiDocs(@PathVariable String service) {
        URI uri = services.get(service);
        if (uri == null) {
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND));
        }
        boolean lb = "lb".equals(uri.getScheme());
        URI docs = UriComponentsBuilder.fromUri(uri).scheme(lb ? "http" : uri.getScheme())
                .replacePath(FASTAPI_SERVICE.equals(service) ? FASTAPI_DOCS_PATH : DOCS_PATH).build().toUri();
        return (lb ? loadBalanced : direct).get().uri(docs).retrieve().bodyToMono(ObjectNode.class)
                .timeout(TIMEOUT)
                .map(ApiDocsController::forGateway)
                .onErrorMap(e -> {
                    log.warn("API 설명을 가져오지 못했다: service={}, reason={}", service, e.toString());
                    return new ResponseStatusException(HttpStatus.BAD_GATEWAY);
                });
    }

    private static ObjectNode forGateway(ObjectNode docs) {
        if (docs.get("paths") instanceof ObjectNode paths) {
            List<String> hidden = paths.propertyNames().stream()
                    .filter(path -> !path.startsWith(PUBLIC_PATH_PREFIX)).toList();
            paths.remove(hidden);
            paths.properties().forEach(path -> {
                requireAccessToken(path.getKey(), path.getValue());
                removeServerHeaders(path.getValue());
                path.getValue().forEach(ApiDocsController::removeServerHeaders);
            });
        }
        ObjectNode securitySchemes = docs.withObjectProperty("components").withObjectProperty("securitySchemes");
        securitySchemes.removeIf(ApiDocsController::isServerHeader);
        securitySchemes.putObject(ACCESS_TOKEN)
                .put("type", "http").put("scheme", "bearer").put("bearerFormat", "JWT")
                .put("description", "로그인 응답의 access token. Bearer는 빼고 토큰만 넣습니다.");
        docs.putArray("servers").addObject().put("url", "/");
        return docs;
    }

    /** 경로 공통 또는 API별 parameters에서 서버용 헤더를 뺀다. */
    private static void removeServerHeaders(JsonNode node) {
        if (node.get("parameters") instanceof ArrayNode parameters) {
            parameters.removeIf(ApiDocsController::isServerHeader);
        }
    }

    // parameters 항목과 apiKey 방식의 securitySchemes 항목은 모두 in과 name으로 헤더를 적는다
    private static boolean isServerHeader(JsonNode node) {
        return "header".equals(node.path("in").asString(""))
                && SERVER_HEADERS.stream().anyMatch(node.path("name").asString("")::equalsIgnoreCase);
    }

    /** 로그인과 토큰 재발급을 뺀 모든 API에 access token이 필요하다고 표시한다. */
    private static void requireAccessToken(String path, JsonNode pathItem) {
        for (HttpMethod method : HttpMethod.values()) {
            if (!(pathItem.get(method.name().toLowerCase(Locale.ROOT)) instanceof ObjectNode operation)
                    || PublicApiPaths.isAnonymousAuthPost(method, PathContainer.parsePath(path))) {
                continue;
            }
            // 서비스가 적어 둔 다른 인증 표시는 지우지 않고 access token을 함께 요구한다
            ArrayNode security = operation.withArrayProperty("security");
            if (security.isEmpty()) {
                security.addObject();
            }
            security.forEach(requirement -> ((ObjectNode) requirement).putArray(ACCESS_TOKEN));
        }
    }
}
