package com.yorijori.identity.config;

import com.yorijori.common.security.AccessTokenKey;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

// 서명은 HS256입니다(2026-12-19 회의 결정). 검증은 Gateway가 같은 JWT_SECRET으로 합니다.
@Configuration
@EnableConfigurationProperties(AuthProperties.class)
public class JwtConfig {

    @Bean
    SecretKey jwtSecretKey(@Value("${identity.auth.jwt.secret}") String secret) {
        return AccessTokenKey.fromSecret(secret);
    }

    @Bean
    JwtEncoder jwtEncoder(SecretKey jwtSecretKey) {
        return NimbusJwtEncoder.withSecretKey(jwtSecretKey).build();
    }
}
