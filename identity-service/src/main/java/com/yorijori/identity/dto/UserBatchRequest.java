package com.yorijori.identity.dto;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.List;

/** 100개 초과는 VALIDATION_ERROR가 아니라 TOO_MANY_IDS라서 서비스에서 확인합니다. */
public record UserBatchRequest(
        @ArraySchema(arraySchema = @Schema(description = "조회할 사용자 ID 목록. 최대 100개"),
                schema = @Schema(example = "3f2b8c1e-6d4a-4f0b-9a57-1c2d3e4f5a6b"))
        @NotNull List<@NotNull @Pattern(regexp = UUID) String> userIds
) {

    private static final String UUID = "[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}";
}
