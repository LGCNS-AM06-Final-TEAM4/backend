package com.yorijori.order.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/** API-ORD-001 응답 (팀 API 명세서 v1.0). */
public record AddCartItemResponse(
        @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String cartItemId,
        @Schema(example = "5006021") String productId,
        @Schema(description = "옵션이 없는 상품은 productId와 같다", example = "5006021") String skuId,
        @Schema(description = "담은 뒤 수량", example = "1") int quantity,
        @Schema(description = "장바구니 전체 상품 줄 수", example = "8") int cartCount
) {}
