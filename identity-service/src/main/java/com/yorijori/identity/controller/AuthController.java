package com.yorijori.identity.controller;

import com.yorijori.identity.config.ApiPaths;
import com.yorijori.identity.dto.SocialLoginRequest;
import com.yorijori.identity.dto.SocialLoginResponse;
import com.yorijori.identity.service.AuthService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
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

    /** API-ID-001 소셜 로그인 */
    @PostMapping("/oauth/{provider}/login")
    public SocialLoginResponse login(@PathVariable String provider, @Valid @RequestBody SocialLoginRequest request) {
        return authService.login(provider, request);
    }
}
