package com.yorijori.order.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** API-ORD-001 요청 본문 (팀 API 명세서 v1.0). ID는 문자열 (DDL VARCHAR(64)). */
public record AddCartItemRequest(
        @Schema(description = "담을 상품 ID", example = "5006021", requiredMode = Schema.RequiredMode.REQUIRED)
        @NotBlank(message = "필수 값이에요.") @Size(max = 64)
        String productId,

        @Schema(description = "SKU ID (선택). 옵션이 하나면 생략 → 서버가 기본 SKU(= productId)로 채움", example = "5006021")
        @Size(max = 64)
        String skuId,

        @Schema(description = "담을 수량 (기본 1, 1~99)", example = "1", defaultValue = "1")
        @Min(value = 1, message = "1 이상이어야 해요.")
        @Max(value = 99, message = "99 이하여야 해요.")
        Integer quantity
) {
    public int quantityOrDefault() {
        return quantity == null ? 1 : quantity;
    }
}
