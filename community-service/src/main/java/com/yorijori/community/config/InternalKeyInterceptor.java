package com.yorijori.community.config;

import com.yorijori.common.security.ServiceRequestAuth;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/** 내부 API는 다른 서비스만 부를 수 있다. X-Internal-Key가 없거나 다르면 401로 거절한다. */
@RequiredArgsConstructor
public class InternalKeyInterceptor implements HandlerInterceptor {

    private final ServiceRequestAuth auth;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // 없는 주소는 401이 아니라 404로 응답하도록 컨트롤러로 가는 요청만 확인한다
        if (handler instanceof HandlerMethod) {
            auth.requireInternal(request);
        }
        return true;
    }
}
