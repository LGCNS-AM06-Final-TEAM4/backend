package com.yorijori.identity.dto;

import io.swagger.v3.oas.annotations.media.Schema;

public record WithdrawalResponse(
        @Schema(description = "탈퇴 요청 ID", example = "9a1c7e52-0b3d-4c8f-8e21-5d6f7a8b9c0d")
        String requestId
) {
}
