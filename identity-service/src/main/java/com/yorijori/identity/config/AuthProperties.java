package com.yorijori.identity.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("identity.auth")
public record AuthProperties(Google google, Jwt jwt, Nickname nickname) {

    public record Google(String tokenUri, String userInfoUri) {
    }

    public record Jwt(Duration accessTtl, Duration refreshTtl) {
    }

    public record Nickname(int suffixDigits, int maxAttempts) {
    }
}
