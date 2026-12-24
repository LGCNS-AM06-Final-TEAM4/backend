package com.yorijori.community.config;

import com.yorijori.common.security.ServiceRequestAuth;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@Import(ServiceRequestAuth.class)
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final ServiceRequestAuth serviceRequestAuth;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new LoginInterceptor()).addPathPatterns("/api/**");
        registry.addInterceptor(new InternalKeyInterceptor(serviceRequestAuth)).addPathPatterns("/internal/**");
    }
}
