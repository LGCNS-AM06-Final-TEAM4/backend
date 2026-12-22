package com.yorijori.order.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 사용자 API(장바구니·주문·내 조합)에 탈퇴 사용자 차단(401)을 건다.
 * 내부 API(/internal/**)는 401 대신 InternalService가 탈퇴 사용자의 데이터를 없는 것처럼 답한다 (공통 규격 삭제 처리).
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final WithdrawnUserInterceptor withdrawnUserInterceptor;

    public WebMvcConfig(WithdrawnUserInterceptor withdrawnUserInterceptor) {
        this.withdrawnUserInterceptor = withdrawnUserInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(withdrawnUserInterceptor)
                .addPathPatterns("/api/v1/cart/**", "/api/v1/orders/**", "/api/v1/my-combinations/**");
    }
}
