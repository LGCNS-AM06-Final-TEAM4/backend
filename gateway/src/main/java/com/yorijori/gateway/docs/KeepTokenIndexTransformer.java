package com.yorijori.gateway.docs;

import java.nio.charset.StandardCharsets;
import org.springdoc.core.properties.SwaggerUiConfigProperties;
import org.springdoc.core.properties.SwaggerUiOAuthProperties;
import org.springdoc.core.providers.ObjectMapperProvider;
import org.springdoc.webflux.ui.SwaggerIndexPageTransformer;
import org.springdoc.webflux.ui.SwaggerWelcomeCommon;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.resource.ResourceTransformerChain;
import org.springframework.web.reactive.resource.TransformedResource;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * 화면에서 다른 서비스 문서로 바꿔도 넣은 토큰을 유지한다.
 *
 * <p>Swagger UI는 문서를 바꿀 때마다 토큰을 비운다. 이를 막는 기본 설정(persistAuthorization)은 토큰을
 * 브라우저 저장소에 남기므로 쓰지 않고, 비우는 동작만 건너뛴다. 토큰은 새로 고치면 사라진다.
 */
@Component
@ConditionalOnBooleanProperty("springdoc.swagger-ui.enabled")
class KeepTokenIndexTransformer extends SwaggerIndexPageTransformer {

    private static final String PLUGINS = "SwaggerUIBundle.plugins.DownloadUrl";
    private static final String KEEP_TOKEN = """
            ,
                  () => ({ statePlugins: { auth: { wrapActions: {
                    restoreAuthorization: original => payload =>
                      Object.keys(payload.authorized).length > 0 ? original(payload) : undefined
                  } } } })""";

    KeepTokenIndexTransformer(SwaggerUiConfigProperties ui, SwaggerUiOAuthProperties oauth,
                              SwaggerWelcomeCommon welcome, ObjectMapperProvider mapper) {
        super(ui, oauth, welcome, mapper);
    }

    @Override
    public Mono<Resource> transform(ServerWebExchange exchange, Resource resource, ResourceTransformerChain chain) {
        return super.transform(exchange, resource, chain).map(result -> {
            // swagger-initializer.js만 TransformedResource로 바뀌어 온다
            if (!(result instanceof TransformedResource initializer)) {
                return result;
            }
            String script = new String(initializer.getByteArray(), StandardCharsets.UTF_8);
            return new TransformedResource(resource,
                    script.replace(PLUGINS, PLUGINS + KEEP_TOKEN).getBytes(StandardCharsets.UTF_8));
        });
    }
}
