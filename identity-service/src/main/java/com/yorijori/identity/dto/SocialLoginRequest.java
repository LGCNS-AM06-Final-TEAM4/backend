package com.yorijori.identity.dto;

import jakarta.validation.constraints.NotBlank;

public record SocialLoginRequest(@NotBlank String authorizationCode, @NotBlank String redirectUri) {

    // record 기본 toString은 인가 코드를 그대로 출력하므로 가립니다.
    @Override
    public String toString() {
        return "SocialLoginRequest[redirectUri=" + redirectUri + "]";
    }
}
