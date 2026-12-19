package com.yorijori.identity.config;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

// 서명은 HS256입니다(2026-12-19 회의 결정). 검증은 Gateway가 같은 JWT_SECRET으로 합니다.
@Slf4j
@Configuration
@EnableConfigurationProperties(AuthProperties.class)
public class JwtConfig {

    private static final int MIN_SECRET_BYTES = 32;

    @Bean
    SecretKey jwtSecretKey(AuthProperties properties) {
        String secret = properties.jwt().secret();
        byte[] key;
        if (secret == null || secret.isBlank()) {
            log.warn("JWT_SECRET이 없어 임시 서명 키를 만듭니다. Gateway가 검증할 수 없으니 함께 실행할 때는 두 곳에 같은 JWT_SECRET을 넣으세요.");
            key = new byte[MIN_SECRET_BYTES];
            new SecureRandom().nextBytes(key);
        } else {
            key = secret.getBytes(StandardCharsets.UTF_8);
            if (key.length < MIN_SECRET_BYTES) {
                throw new IllegalStateException("JWT_SECRET은 32바이트 이상이어야 합니다.");
            }
        }
        return new SecretKeySpec(key, "HmacSHA256");
    }

    @Bean
    JwtEncoder jwtEncoder(SecretKey jwtSecretKey) {
        return NimbusJwtEncoder.withSecretKey(jwtSecretKey).build();
    }
}
