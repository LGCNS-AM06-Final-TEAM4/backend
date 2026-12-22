package com.yorijori.identity.dto;

import com.yorijori.identity.domain.UserAccount;
import com.yorijori.identity.domain.UserStatus;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public record UserBatchResponse(
        List<Profile> items,
        @ArraySchema(arraySchema = @Schema(description = "찾지 못한 사용자 ID 목록. 없으면 빈 배열"),
                schema = @Schema(example = "7c9e2d10-5b8f-4a36-b1d4-8e0f1a2b3c4d"))
        List<String> notFoundIds
) {

    @Schema(name = "UserProfile")
    public record Profile(
            @Schema(description = "사용자 ID", example = "3f2b8c1e-6d4a-4f0b-9a57-1c2d3e4f5a6b")
            String userId,
            @Schema(description = "닉네임. 탈퇴한 사용자는 \"탈퇴한 사용자\"", example = "요리왕")
            String nickname,
            @Schema(description = "프로필 사진 주소. 없거나 탈퇴한 사용자면 null", nullable = true)
            String profileImageUrl
    ) {

        private static final String WITHDRAWN_NICKNAME = "탈퇴한 사용자";

        /** 탈퇴한 사용자의 원래 닉네임과 사진은 내보내지 않습니다. */
        public static Profile from(UserAccount user) {
            if (user.getStatus() == UserStatus.WITHDRAWN) {
                return new Profile(user.getUserId(), WITHDRAWN_NICKNAME, null);
            }
            return new Profile(user.getUserId(), user.getNickname(), user.getProfileImageUrl());
        }
    }
}
