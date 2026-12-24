package com.yorijori.identity.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Gateway가 검증한 토큰의 sub(사용자 ID)를 헤더에서 읽습니다. 서비스는 JWT를 다시 검증하지 않습니다.
 * Gateway를 거치지 않은 요청이 외부에서 들어오지 못하게 네트워크에서 막는 것이 전제입니다.
 */
class GatewayUserIdFilter extends OncePerRequestFilter {

    // Gateway가 토큰을 확인한 뒤 넣는 헤더입니다. 외부에서 온 값은 Gateway가 지웁니다.
    static final String USER_ID_HEADER = "X-User-Id";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String userId = request.getHeader(USER_ID_HEADER);
        if (StringUtils.hasText(userId)) {
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(userId, null, List.of()));
            SecurityContextHolder.setContext(context);
        }
        chain.doFilter(request, response);
    }
}
