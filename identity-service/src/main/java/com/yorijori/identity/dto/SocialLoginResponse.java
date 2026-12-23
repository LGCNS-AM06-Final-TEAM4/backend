package com.yorijori.identity.dto;

import com.yorijori.identity.domain.UserAccount;
import io.swagger.v3.oas.annotations.media.Schema;

/** expiresIn은 access token의 남은 시간(초)입니다. */
public record SocialLoginResponse(
        @Schema(description = "Authorization: Bearer 헤더에 넣을 토큰", example = "access token")
        String accessToken,
        @Schema(description = "access token 유효 시간(초)", example = "1800")
        long expiresIn,
        @Schema(description = "이번 요청으로 가입했는지 여부", example = "true")
        boolean isNewUser,
        @Schema(description = "온보딩 완료 여부. 취향 서비스 연동 전이라 지금은 항상 false입니다.", example = "false")
        boolean onboardingCompleted,
        User user
) {

    public record User(
            @Schema(description = "사용자 ID", example = "3f2b8c1e-6d4a-4f0b-9a57-1c2d3e4f5a6b")
            String userId,
            @Schema(description = "닉네임", example = "요리사1234")
            String nickname,
            @Schema(description = "프로필 사진 주소. 없으면 null", nullable = true)
            String profileImageUrl
    ) {

        public static User from(UserAccount account) {
            return new User(account.getUserId(), account.getNickname(), account.getProfileImageUrl());
        }
    }
}
