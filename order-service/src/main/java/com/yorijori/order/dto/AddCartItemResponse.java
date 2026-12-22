package com.yorijori.order.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/** API-ORD-001 응답 (팀 API 명세서 v1.0). */
public record AddCartItemResponse(
        @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String cartItemId,
        @Schema(example = "5006021") String productId,
        @Schema(description = "옵션이 없는 상품은 productId와 같다", example = "5006021") String skuId,
        @Schema(description = "담은 뒤 수량", example = "1") int quantity,
        @Schema(description = "장바구니 배지 수: 일반 상품 행·조합 묶음을 각 1개로 셈 (품절 포함, 수량·구성품은 안 더함, ORD-005와 같음)", example = "3") int cartCount
) {}
