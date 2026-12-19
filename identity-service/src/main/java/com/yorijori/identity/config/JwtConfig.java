package com.yorijori.identity.config;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

// TODO [미정] 서명 방식(HS256 공유키 / RS256 공개키)은 Gateway 담당과 맞춰야 합니다. 지금은 HS256입니다.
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
            log.warn("JWT_SECRET이 없어 임시 서명 키를 만듭니다. 재시작하면 기존 access token은 모두 무효가 됩니다.");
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

    @Bean
    JwtDecoder jwtDecoder(SecretKey jwtSecretKey) {
        return NimbusJwtDecoder.withSecretKey(jwtSecretKey).build();
    }
}
