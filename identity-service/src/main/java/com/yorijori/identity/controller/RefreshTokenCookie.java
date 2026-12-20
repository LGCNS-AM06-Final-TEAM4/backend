package com.yorijori.identity.controller;

import com.yorijori.identity.config.ApiPaths;
import com.yorijori.identity.config.AuthProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class RefreshTokenCookie {

    // TODO [미정] 쿠키 이름과 경로는 제안값입니다. 재발급·로그아웃만 쓰므로 인증 경로로 좁혔습니다.
    private static final String NAME = "refresh_token";

    private final AuthProperties properties;

    ResponseCookie create(String refreshToken) {
        return ResponseCookie.from(NAME, refreshToken)
                .httpOnly(true)
                .secure(true)
                .sameSite("Strict")
                .path(ApiPaths.AUTH)
                .maxAge(properties.jwt().refreshTtl())
                .build();
    }
}
