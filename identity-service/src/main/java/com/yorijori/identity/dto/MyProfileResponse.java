package com.yorijori.identity.dto;

import com.yorijori.identity.domain.SocialAccount;
import com.yorijori.identity.domain.UserAccount;
import io.swagger.v3.oas.annotations.media.Schema;

public record MyProfileResponse(
        @Schema(description = "사용자 ID", example = "3f2b8c1e-6d4a-4f0b-9a57-1c2d3e4f5a6b")
        String userId,
        @Schema(description = "닉네임", example = "요리사1234")
        String nickname,
        @Schema(description = "프로필 사진 주소. 없으면 null", nullable = true)
        String profileImageUrl,
        @Schema(description = "가입할 때 사용한 소셜 로그인 제공자", example = "GOOGLE")
        String provider
) {

    public static MyProfileResponse from(SocialAccount account) {
        UserAccount user = account.getUser();
        return new MyProfileResponse(user.getUserId(), user.getNickname(), user.getProfileImageUrl(),
                account.getProvider().name());
    }
}
