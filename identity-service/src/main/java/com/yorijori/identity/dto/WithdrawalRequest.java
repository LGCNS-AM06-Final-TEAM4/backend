package com.yorijori.identity.dto;

import io.swagger.v3.oas.annotations.media.Schema;

public record WithdrawalRequest(
        @Schema(description = "탈퇴 동의 여부. true여야 합니다", example = "true",
                requiredMode = Schema.RequiredMode.REQUIRED)
        Boolean agreed
) {
}
