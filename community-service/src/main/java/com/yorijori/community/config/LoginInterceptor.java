package com.yorijori.community.config;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.util.StringUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 커뮤니티 API는 조회도 로그인이 필요하다. Gateway가 토큰을 검증하고 넣어 준 사용자 ID가 없으면 401로 거절한다.
 * 토큰은 다시 검증하지 않는다.
 */
public class LoginInterceptor implements HandlerInterceptor {

    public static final String USER_ID_HEADER = "X-User-Id";

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // 없는 주소는 401이 아니라 404로 응답하도록 컨트롤러로 가는 요청만 확인한다
        if (handler instanceof HandlerMethod && !StringUtils.hasText(request.getHeader(USER_ID_HEADER))) {
            throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        }
        return true;
    }
}
