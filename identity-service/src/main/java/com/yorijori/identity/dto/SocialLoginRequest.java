package com.yorijori.identity.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;

public record SocialLoginRequest(
        @Schema(description = "프론트가 소셜 인증 후 받은 인가 코드", example = "인가 코드")
        @NotBlank String authorizationCode,
        @Schema(description = "인가 코드를 받을 때 사용한 콜백 주소", example = "프론트 콜백 주소")
        @NotBlank String redirectUri
) {

    // record 기본 toString은 인가 코드를 그대로 출력하므로 가립니다.
    @Override
    public String toString() {
        return "SocialLoginRequest[redirectUri=" + redirectUri + "]";
    }
}
