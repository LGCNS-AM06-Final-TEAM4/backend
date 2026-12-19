package com.yorijori.gateway.auth;

import java.util.Arrays;
import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/** API 명세서 v1.0에서 인증이 '비로그인 허용'인 API. 여기에 없는 경로는 모두 로그인이 필요합니다. */
final class PublicApis {

    /** 토큰을 새로 받는 API라서 만료된 access token이 함께 와도 검사하지 않습니다. */
    private static final List<PathPattern> TOKEN_ISSUE = patterns(
            "/api/v1/auth/oauth/{provider}/login",
            "/api/v1/auth/token/refresh");

    private static final List<PathPattern> PUBLIC_GET = patterns(
            "/api/v1/products/{productId}",
            "/api/v1/products/{productId}/reviews",
            "/api/v1/products/search/popular",
            "/api/v1/feeds",
            "/api/v1/feeds/{feedId}",
            "/api/v1/feeds/search/autocomplete",
            "/api/v1/hashtags/popular");

    /** {productId}, {feedId}와 모양이 같지만 로그인이 필요한 조회입니다. */
    private static final List<PathPattern> LOGIN_GET = patterns(
            "/api/v1/products/search",
            "/api/v1/feeds/me",
            "/api/v1/feeds/shareable-combinations");

    private PublicApis() {
    }

    static boolean issuesToken(ServerHttpRequest request) {
        return request.getMethod() == HttpMethod.POST && matches(TOKEN_ISSUE, request);
    }

    static boolean allowsAnonymous(ServerHttpRequest request) {
        return request.getMethod() == HttpMethod.GET
                && matches(PUBLIC_GET, request)
                && !matches(LOGIN_GET, request);
    }

    private static boolean matches(List<PathPattern> patterns, ServerHttpRequest request) {
        PathContainer path = request.getPath().pathWithinApplication();
        return patterns.stream().anyMatch(pattern -> pattern.matches(path));
    }

    private static List<PathPattern> patterns(String... patterns) {
        return Arrays.stream(patterns).map(PathPatternParser.defaultInstance::parse).toList();
    }
}
