package com.yorijori.order.config;

import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.properties.SwaggerUiConfigProperties;
import org.springdoc.core.properties.SwaggerUiOAuthProperties;
import org.springdoc.core.providers.ObjectMapperProvider;
import org.springdoc.webmvc.ui.SwaggerIndexPageTransformer;
import org.springdoc.webmvc.ui.SwaggerIndexTransformer;
import org.springdoc.webmvc.ui.SwaggerWelcomeCommon;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.resource.ResourceTransformerChain;
import org.springframework.web.servlet.resource.TransformedResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Swagger 화면을 영역별 묶음으로 나누고, 묶음 안은 API 번호 순서로 보여 준다.
 *
 * 묶음 (API-ID 기준):
 *   1. 장바구니      API-ORD-001~010
 *   2. 주문·결제     API-ORD-011~014
 *   3. 내 조합       API-ORD-021·023~025
 *   4. 내부 API      API-ORD-I01~I05
 *
 * 규칙: @Operation(summary = "API-ORD-001 ...") 처럼 summary 맨 앞에 API-ID를 쓰면
 * 자동으로 맞는 묶음의 제자리에 들어간다. 컨트롤러에 @Tag를 붙일 필요 없다(붙여도 여기서 덮어쓴다).
 *
 * 묶음 안 순서는 Swagger UI의 operationsSorter(아래 indexPageTransformer)가 summary 번호로 정렬한다.
 * 이게 없으면 같은 주소에 PATCH(006)와 DELETE(008)가 있을 때 HTTP 메서드 고정 순서로 나와 번호가 뒤섞인다.
 */
@Configuration
public class SwaggerOrderConfig {

    /** "API-ORD-001", "API-ORD-I01", "API-CAT-I01" 등. */
    private static final Pattern API_ID = Pattern.compile("^API-([A-Z]+)-(I?)(\\d+)");

    /** 묶음 이름과 설명. 키는 정렬 순서. */
    private static final Map<String, String> GROUPS = new LinkedHashMap<>();
    static {
        GROUPS.put("1. 장바구니", "API-ORD-001~010 · 담기, 다시 담기, 조회, 수량 변경, 선택 금액, 삭제");
        GROUPS.put("2. 주문·결제", "API-ORD-011~014 · 장바구니 결제, 바로 구매, 주문 내역, 주문 상세");
        GROUPS.put("3. 내 조합", "API-ORD-021·023~025 · 저장 조합(나만의 조합), 구매 조합");
        GROUPS.put("4. 내부 API", "API-ORD-I01~I05 · 다른 서비스가 부르는 API (Gateway 비노출)");
    }

    @Bean
    public OpenApiCustomizer groupByArea() {
        return openApi -> {
            if (openApi.getPaths() == null) return;

            java.util.Set<String> used = new java.util.HashSet<>();
            openApi.getPaths().values().forEach(pathItem ->
                    pathItem.readOperations().forEach(op -> {
                        String group = groupOf(op.getSummary());
                        if (group == null) return;
                        op.setTags(List.of(group));
                        used.add(group);
                    }));

            // API가 하나라도 있는 묶음만 보여 준다 (아직 안 만든 주문·결제 등은 만들면 자동으로 나타남)
            List<Tag> tags = new ArrayList<>();
            GROUPS.forEach((name, desc) -> {
                if (used.contains(name)) tags.add(new Tag().name(name).description(desc));
            });
            openApi.setTags(tags);

            // 주소 목록도 번호 순서로 (JSON 문서를 직접 볼 때 읽기 쉽게)
            List<Map.Entry<String, PathItem>> paths = new ArrayList<>(openApi.getPaths().entrySet());
            paths.sort(Comparator.comparing(e -> firstKey(e.getValue())));
            var reordered = new io.swagger.v3.oas.models.Paths();
            paths.forEach(e -> reordered.addPathItem(e.getKey(), e.getValue()));
            openApi.setPaths(reordered);
        };
    }

    /**
     * Swagger UI 설정(swagger-initializer.js)에 operationsSorter를 넣어
     * 묶음 안의 API를 summary 번호 순서로 정렬한다. 정렬 키는 sortKey()와 같은 규칙.
     */
    @Bean
    public SwaggerIndexTransformer indexPageTransformer(SwaggerUiConfigProperties uiConfig,
                                                       SwaggerUiOAuthProperties oauth,
                                                       SwaggerWelcomeCommon welcome,
                                                       ObjectMapperProvider mapper) {
        return new SwaggerIndexPageTransformer(uiConfig, oauth, welcome, mapper) {
            @Override
            public Resource transform(HttpServletRequest request, Resource resource,
                                      ResourceTransformerChain chain) throws IOException {
                Resource result = super.transform(request, resource, chain);
                if (!"swagger-initializer.js".equals(resource.getFilename())) return result;
                String js = new String(result.getContentAsByteArray(), StandardCharsets.UTF_8);
                String anchor = "window.ui = SwaggerUIBundle({";
                if (!js.contains(anchor) || js.contains("operationsSorter")) return result;
                js = js.replace(anchor, anchor + "\n" + OPERATIONS_SORTER_JS);
                return new TransformedResource(resource, js.getBytes(StandardCharsets.UTF_8));
            }
        };
    }

    private static final String OPERATIONS_SORTER_JS = """
                operationsSorter: (a, b) => {
                  const key = (s) => {
                    const m = /^API-([A-Z]+)-(I?)(\\d+)/.exec(s || "");
                    if (!m) return "9";
                    return (m[1] === "ORD" ? "0" : "1" + m[1]) + "-" + (m[2] ? "1" : "0") + "-" + m[3].padStart(3, "0");
                  };
                  return key(a.getIn(["operation", "summary"])).localeCompare(key(b.getIn(["operation", "summary"])));
                },""";

    /** summary의 API-ID로 묶음 이름을 정한다. API-ID가 없으면 null(기존 태그 유지). */
    static String groupOf(String summary) {
        if (summary == null) return null;
        Matcher m = API_ID.matcher(summary);
        if (!m.find()) return null;
        if (!m.group(1).equals("ORD")) return null;
        if (!m.group(2).isEmpty()) return "4. 내부 API";
        int n = Integer.parseInt(m.group(3));
        if (n <= 10) return "1. 장바구니";
        if (n <= 14) return "2. 주문·결제";
        return "3. 내 조합";
    }

    private static String firstKey(PathItem item) {
        return item.readOperations().stream()
                .map(Operation::getSummary)
                .map(SwaggerOrderConfig::sortKey)
                .min(String::compareTo)
                .orElse("9");
    }

    /** ORD 공개 API → ORD 내부(I) API → 다른 서비스 → 규칙 없는 것 순서. 번호는 3자리로 맞춰 비교. */
    static String sortKey(String summary) {
        if (summary == null) return "9";
        Matcher m = API_ID.matcher(summary);
        if (!m.find()) return "9";
        String service = m.group(1).equals("ORD") ? "0" : "1" + m.group(1);
        String internal = m.group(2).isEmpty() ? "0" : "1";
        return service + "-" + internal + "-" + String.format("%03d", Integer.parseInt(m.group(3)));
    }
}
