package com.yorijori.identity.dto;

import com.yorijori.identity.domain.UserAccount;
import io.swagger.v3.oas.annotations.media.Schema;

public record ProfileUpdateResponse(
        @Schema(description = "사용자 ID", example = "3f2b8c1e-6d4a-4f0b-9a57-1c2d3e4f5a6b")
        String userId,
        @Schema(description = "수정 후 닉네임", example = "요리왕")
        String nickname,
        @Schema(description = "수정 후 프로필 사진 주소. 없으면 null", nullable = true)
        String profileImageUrl
) {

    public static ProfileUpdateResponse from(UserAccount user) {
        return new ProfileUpdateResponse(user.getUserId(), user.getNickname(), user.getProfileImageUrl());
    }
}
