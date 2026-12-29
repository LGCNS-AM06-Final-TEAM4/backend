package com.yorijori.identity.controller;

import com.yorijori.identity.config.ApiPaths;
import com.yorijori.identity.config.AuthProperties;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class RefreshTokenCookie {

    // TODO [미정] 쿠키 이름과 경로는 제안값입니다. 재발급·로그아웃만 쓰므로 인증 경로로 좁혔습니다.
    static final String NAME = "refresh_token";

    private final AuthProperties properties;

    ResponseCookie create(String refreshToken) {
        return build(refreshToken, properties.jwt().refreshTtl());
    }

    /** 이름과 경로가 발급할 때와 같아야 브라우저가 쿠키를 지웁니다. */
    ResponseCookie expire() {
        return build("", Duration.ZERO);
    }

    private ResponseCookie build(String value, Duration maxAge) {
        return ResponseCookie.from(NAME, value)
                .httpOnly(true)
                .secure(true)
                .sameSite("Strict")
                .path(ApiPaths.AUTH)
                .maxAge(maxAge)
                .build();
    }
}
