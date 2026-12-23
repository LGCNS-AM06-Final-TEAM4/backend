package com.yorijori.gateway.filter;

import java.util.List;
import java.util.stream.Stream;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

public final class PublicApiPaths {

    // 로그인 전에 부르는 API라 토큰 없이 통과시킵니다. 나머지는 모두 로그인이 필요합니다.
    private static final List<PathPattern> ANONYMOUS_AUTH_POST = patterns(
            "/api/v1/auth/oauth/{provider}/login", "/api/v1/auth/token/refresh");

    private PublicApiPaths() {
    }

    static boolean isAnonymousAuthPost(ServerHttpRequest request) {
        return isAnonymousAuthPost(request.getMethod(), request.getPath().pathWithinApplication());
    }

    /** API 문서에서 토큰이 필요 없는 API를 가릴 때도 같은 목록을 쓴다. */
    public static boolean isAnonymousAuthPost(HttpMethod method, PathContainer path) {
        return method == HttpMethod.POST && isUnambiguous(path) && matches(ANONYMOUS_AUTH_POST, path);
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
