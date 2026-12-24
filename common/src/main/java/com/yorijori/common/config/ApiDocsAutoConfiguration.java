package com.yorijori.common.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.info.Info;
import java.util.Comparator;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.PropertySource;

/**
 * springdoc webmvc-api를 의존하는 Spring MVC 서비스의 API 설명(/v3/api-docs) 공통 설정.
 *
 * <p>기본은 꺼짐이고 SWAGGER_ENABLED=true일 때만 열린다. 화면은 gateway에만 있다.
 * 서비스는 application.yml, {@code OpenAPI} 빈, {@code @OpenAPIDefinition}으로 바꿀 수 있다.
 * 아직 자기 화면(webmvc-ui)을 쓰는 서비스는 건드리지 않는다. webmvc-api로 바꾸면 그때부터 적용된다.
 */
@AutoConfiguration(beforeName = "org.springdoc.core.configuration.SpringDocConfiguration")
@ConditionalOnWebApplication(type = Type.SERVLET)
@ConditionalOnClass(OpenApiCustomizer.class)
@ConditionalOnMissingClass("org.springdoc.webmvc.ui.SwaggerConfig")
@PropertySource("classpath:com/yorijori/common/config/api-docs.properties")
public class ApiDocsAutoConfiguration {

    /** summary 맨 앞의 API 번호. 예: API-ORD-001, 내부 API는 API-ORD-I01 */
    private static final Pattern API_ID = Pattern.compile("^API-[A-Z]+-(I?)(\\d+)");
    private static final int LAST = Integer.MAX_VALUE;
    private static final int INTERNAL_OFFSET = 1_000_000;

    @Bean
    @ConditionalOnMissingBean
    OpenAPI openApi(@Value("${spring.application.name:API}") String serviceName) {
        return new OpenAPI().info(new Info().title(serviceName).version("v1")
                .description("응답은 모두 success, data, error로 감쌉니다. 실패하면 error.code로 구분합니다."));
    }

    /** API 번호 순서로 보여 준다. 번호가 없는 API는 원래 순서대로 뒤에 둔다. */
    @Bean
    OpenApiCustomizer sortByApiId() {
        return openApi -> {
            if (openApi.getPaths() == null) {
                return;
            }
            Paths sorted = new Paths();
            sorted.setExtensions(openApi.getPaths().getExtensions());
            openApi.getPaths().entrySet().stream()
                    .sorted(Comparator.comparingInt((Map.Entry<String, PathItem> path) -> order(path.getValue())))
                    .forEach(path -> sorted.addPathItem(path.getKey(), path.getValue()));
            openApi.setPaths(sorted);
        };
    }

    private static int order(PathItem path) {
        return path.readOperations().stream().map(Operation::getSummary)
                .mapToInt(ApiDocsAutoConfiguration::order).min().orElse(LAST);
    }

    private static int order(String summary) {
        Matcher id = API_ID.matcher(summary == null ? "" : summary);
        if (!id.find()) {
            return LAST;
        }
        return Integer.parseInt(id.group(2)) + (id.group(1).isEmpty() ? 0 : INTERNAL_OFFSET);
    }
}
