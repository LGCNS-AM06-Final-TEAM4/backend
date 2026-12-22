package com.yorijori.identity.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

/** 서비스 간 호출인지 내부 공유 키 헤더로 확인합니다. 키 설정이 비어 있으면 모든 호출을 거절합니다. */
@Slf4j
class InternalApiKeyFilter extends OncePerRequestFilter {

    private final String apiKey;

    InternalApiKeyFilter(String apiKey) {
        this.apiKey = apiKey;
        if (!StringUtils.hasText(apiKey)) {
            log.warn("INTERNAL_API_KEY가 없어 내부 API 호출을 모두 401로 거절합니다.");
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (matches(request.getHeader(SwaggerConfig.INTERNAL_KEY_HEADER))) {
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("internal", null, List.of()));
            SecurityContextHolder.setContext(context);
        }
        chain.doFilter(request, response);
    }

    // 걸린 시간으로 키를 추측하지 못하도록 equals 대신 MessageDigest.isEqual로 비교합니다.
    private boolean matches(String key) {
        return StringUtils.hasText(apiKey) && key != null
                && MessageDigest.isEqual(apiKey.getBytes(StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8));
    }
}
