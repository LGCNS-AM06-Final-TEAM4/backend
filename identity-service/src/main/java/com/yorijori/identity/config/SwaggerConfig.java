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
@SecurityScheme(name = SwaggerConfig.INTERNAL_KEY_SCHEME, type = SecuritySchemeType.APIKEY,
        in = SecuritySchemeIn.HEADER, paramName = SwaggerConfig.INTERNAL_KEY_HEADER,
        description = "서비스 간 호출에 쓰는 내부 공유 키")
public class SwaggerConfig {

    // TODO [미정] 헤더 이름은 제안값입니다. 호출하는 서비스와 같은 이름을 써야 합니다.
    static final String INTERNAL_KEY_HEADER = "X-Internal-Key";
    public static final String INTERNAL_KEY_SCHEME = "internalKey";
    public static final String REFRESH_TOKEN_SCHEME = "refreshToken";
}
