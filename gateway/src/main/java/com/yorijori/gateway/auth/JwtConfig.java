package com.yorijori.gateway.auth;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;

@Configuration
class JwtConfig {

    private static final Logger log = LoggerFactory.getLogger(JwtConfig.class);
    private static final int MIN_SECRET_BYTES = 32;

    /** identity-service가 HS256으로 서명한 access token의 서명과 만료를 검증합니다. */
    @Bean
    ReactiveJwtDecoder jwtDecoder(@Value("${gateway.auth.jwt-secret}") String secret) {
        byte[] key;
        if (secret.isBlank()) {
            log.warn("JWT_SECRET이 없어 모든 access token을 거부합니다. identity-service와 같은 값을 넣으세요.");
            key = new byte[MIN_SECRET_BYTES];
            new SecureRandom().nextBytes(key);
        } else {
            key = secret.getBytes(StandardCharsets.UTF_8);
            if (key.length < MIN_SECRET_BYTES) {
                throw new IllegalStateException("JWT_SECRET은 32바이트 이상이어야 합니다.");
            }
        }
        return NimbusReactiveJwtDecoder.withSecretKey(new SecretKeySpec(key, "HmacSHA256")).build();
    }
}
