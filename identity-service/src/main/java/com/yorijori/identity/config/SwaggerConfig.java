package com.yorijori.identity.config;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeIn;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import org.springframework.context.annotation.Configuration;

@Configuration
@OpenAPIDefinition(info = @Info(title = "요리조리 identity-service API", version = "v1",
        description = "회원·인증 API. 응답은 모두 success, data, error로 감쌉니다."))
@SecurityScheme(name = SwaggerConfig.REFRESH_TOKEN_SCHEME, type = SecuritySchemeType.APIKEY,
        in = SecuritySchemeIn.COOKIE, paramName = "refresh_token",
        description = "로그인하면 브라우저가 저장하는 HttpOnly 쿠키. 여기에 값을 넣어도 전송되지 않습니다.")
public class SwaggerConfig {

    public static final String REFRESH_TOKEN_SCHEME = "refreshToken";
}
