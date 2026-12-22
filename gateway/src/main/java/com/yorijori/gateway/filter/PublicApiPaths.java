package com.yorijori.gateway.filter;

import java.util.List;
import java.util.stream.Stream;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

final class PublicApiPaths {

    // API 명세서 v1.0의 '비로그인 허용' GET 경로입니다.
    private static final List<PathPattern> PUBLIC_GET = patterns(
            "/api/v1/products/{productId}", "/api/v1/products/{productId}/reviews",
            "/api/v1/products/search/popular", "/api/v1/feeds", "/api/v1/feeds/{feedId}",
            "/api/v1/feeds/popular-combinations", "/api/v1/feeds/search", "/api/v1/feeds/search/autocomplete",
            "/api/v1/hashtags/popular");
    private static final List<PathPattern> ANONYMOUS_AUTH_POST = patterns(
            "/api/v1/auth/oauth/{provider}/login", "/api/v1/auth/token/refresh");
    // 상품·피드 상세의 단일 ID 패턴과 겹치는 로그인 필수 GET 경로입니다.
    private static final List<PathPattern> PROTECTED_GET = patterns(
            "/api/v1/products/search", "/api/v1/feeds/me", "/api/v1/feeds/shareable-combinations");

    private PublicApiPaths() {
    }

    static boolean allowsAnonymous(ServerHttpRequest request) {
        PathContainer path = request.getPath().pathWithinApplication();
        return (request.getMethod() == HttpMethod.GET || request.getMethod() == HttpMethod.HEAD)
                && isUnambiguous(path) && !matches(PROTECTED_GET, path) && matches(PUBLIC_GET, path);
    }

    static boolean isAnonymousAuthPost(ServerHttpRequest request) {
        PathContainer path = request.getPath().pathWithinApplication();
        return request.getMethod() == HttpMethod.POST && isUnambiguous(path) && matches(ANONYMOUS_AUTH_POST, path);
    }

    private static boolean isUnambiguous(PathContainer path) {
        return path.elements().stream().noneMatch(PublicApiPaths::isAmbiguousSegment);
    }

    private static boolean isAmbiguousSegment(PathContainer.Element element) {
        if (!(element instanceof PathContainer.PathSegment segment)) {
            return false;
        }
        String value = segment.valueToMatch();
        return !segment.parameters().isEmpty() || value.equals(".") || value.equals("..")
                || value.chars().anyMatch(ch -> ch == '/' || ch == '\\' || ch == '%' || ch == ';');
    }

    private static boolean matches(List<PathPattern> patterns, PathContainer path) {
        return patterns.stream().anyMatch(pattern -> pattern.matches(path));
    }

    private static List<PathPattern> patterns(String... patterns) {
        return Stream.of(patterns).map(PathPatternParser.defaultInstance::parse).toList();
    }
}
