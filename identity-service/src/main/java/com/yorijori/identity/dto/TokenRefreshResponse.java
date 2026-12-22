package com.yorijori.identity.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/** expiresIn은 access token의 남은 시간(초)입니다. */
public record TokenRefreshResponse(
        @Schema(description = "새로 발급한 access token", example = "새 access token")
        String accessToken,
        @Schema(description = "access token 유효 시간(초)", example = "1800")
        long expiresIn
) {
}
