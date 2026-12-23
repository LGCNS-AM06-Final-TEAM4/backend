package com.yorijori.common.config;

import com.yorijori.common.exception.CommonExceptionHandler;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type;
import org.springframework.context.annotation.Bean;

/** common을 의존하는 Spring MVC 서비스에 공통 예외 처리기를 등록한다. WebFlux인 gateway에는 등록하지 않는다. */
@AutoConfiguration
@ConditionalOnWebApplication(type = Type.SERVLET)
public class CommonExceptionHandlerAutoConfiguration {

    @Bean
    CommonExceptionHandler commonExceptionHandler() {
        return new CommonExceptionHandler();
    }
}
