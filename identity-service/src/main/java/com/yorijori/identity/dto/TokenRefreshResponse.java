package com.yorijori.identity.dto;

/** expiresIn은 access token의 남은 시간(초)입니다. */
public record TokenRefreshResponse(String accessToken, long expiresIn) {
}
