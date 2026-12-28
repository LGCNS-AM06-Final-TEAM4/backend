package com.yorijori.identity.dto;

import io.swagger.v3.oas.annotations.media.Schema;

public record NicknameAvailabilityResponse(
        @Schema(description = "확인한 닉네임", example = "요리왕")
        String nickname,
        @Schema(description = "사용 가능 여부", example = "false")
        boolean available,
        @Schema(description = "사용할 수 없는 이유. 사용할 수 있으면 null", example = "DUPLICATED", nullable = true)
        Reason reason
) {

    public enum Reason {
        INVALID_FORMAT,
        DUPLICATED
    }

    public static NicknameAvailabilityResponse available(String nickname) {
        return new NicknameAvailabilityResponse(nickname, true, null);
    }

    public static NicknameAvailabilityResponse unavailable(String nickname, Reason reason) {
        return new NicknameAvailabilityResponse(nickname, false, reason);
    }
}
