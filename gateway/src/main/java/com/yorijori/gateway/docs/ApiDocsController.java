package com.yorijori.gateway.docs;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springdoc.core.properties.AbstractSwaggerUiConfigProperties.SwaggerUrl;
import org.springdoc.core.properties.SwaggerUiConfigProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.cloud.client.loadbalancer.reactive.ReactorLoadBalancerExchangeFilterFunction;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import tools.jackson.databind.node.ObjectNode;

/**
 * 통합 Swagger 화면이 읽는 서비스별 API 설명. SWAGGER_ENABLED=true일 때만 만들어진다.
 *
 * <p>Gateway 라우트로 만들지 않아서 로그인 확인 필터에 문서용 예외를 둘 필요가 없다.
 * 서비스가 준 설명에서 외부 경로(/api/)만 남기고, 화면의 "실행"이 Gateway로 나가도록 서버 주소를 바꾼다.
 */
@RestController
@ConditionalOnBooleanProperty("springdoc.api-docs.enabled")
class ApiDocsController {

    private static final Logger log = LoggerFactory.getLogger(ApiDocsController.class);
    private static final String DOCS_PATH = "/v3/api-docs";
    private static final String FASTAPI_SERVICE = "combination-service";
    private static final String FASTAPI_DOCS_PATH = "/openapi.json";
    private static final String PUBLIC_PATH_PREFIX = "/api/";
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
        }
        docs.putArray("servers").addObject().put("url", "/");
        return docs;
    }
}
