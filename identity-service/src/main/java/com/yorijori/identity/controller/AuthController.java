package com.yorijori.identity.controller;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.identity.config.ApiPaths;
import com.yorijori.identity.dto.SocialLoginRequest;
import com.yorijori.identity.dto.SocialLoginResponse;
import com.yorijori.identity.dto.TokenRefreshResponse;
import com.yorijori.identity.service.AuthService;
import com.yorijori.identity.service.SocialLoginResult;
import com.yorijori.identity.service.TokenRefreshResult;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(ApiPaths.AUTH)
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final RefreshTokenCookie refreshTokenCookie;

    /** API-ID-001 소셜 로그인 */
    @PostMapping("/oauth/{provider}/login")
    public ResponseEntity<ApiResponse<SocialLoginResponse>> login(
            @PathVariable String provider, @Valid @RequestBody SocialLoginRequest request) {
        SocialLoginResult result = authService.login(provider, request);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.create(result.refreshToken()).toString())
                .body(ApiResponse.ok(result.response()));
    }

    /** API-ID-002 토큰 재발급 */
    @PostMapping("/token/refresh")
    public ResponseEntity<ApiResponse<TokenRefreshResponse>> refresh(
            @CookieValue(name = RefreshTokenCookie.NAME, required = false) String refreshToken) {
        TokenRefreshResult result = authService.refresh(refreshToken);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.create(result.refreshToken()).toString())
                .body(ApiResponse.ok(result.response()));
    }
}
