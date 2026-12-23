package com.yorijori.order.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/** API-ORD-004 장바구니 조회 응답 (팀 API 명세서 v1.0). */
public final class CartView {

    private CartView() {}

    @Schema(description = "API-ORD-004 응답")
    public record Cart(
            @Schema(description = "조합 영역, 최근 담은 순") List<Combination> combinations,
            @Schema(description = "담은 상품 영역 (일반 상품), 최근 담은 순") List<Item> items,
            @Schema(description = "전체 상품 줄 수 (일반 + 조합 안)", example = "7") int totalCount
    ) {}

    public record Combination(
            @Schema(description = "장바구니 조합 ID (= cart_entry.entry_id)", example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd")
            String cartCombinationId,
            @Schema(description = "AI_COMBINATION | FEED | SAVED_COMBINATION | REORDER") String sourceType,
            @Schema(description = "출처 ID (조합 ID / 피드 ID / 저장 조합 ID / 구매 조합 ID)") String sourceId,
            @Schema(description = "조합 상세 보기(C-01)용. AI 조합은 null (상세는 S-08)") DetailRef detailRef,
            String title,
            @Schema(description = "FEED만. 조회 때 받음, 실패하면 null") String authorNickname,
            int itemCount,
            @Schema(description = "품절 포함 합") long amount,
            @Schema(description = "품절 제외 합 (결제 금액)") long payableAmount,
            List<Item> items
    ) {}

    /** type: SAVED(저장 조합 ID) | PURCHASED(구매 조합 ID) | FEED(피드 ID). */
    public record DetailRef(@Schema(example = "SAVED") String type, @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String id) {}

    /** 장바구니 상품 (일반 상품, 조합 안 상품 공통). */
    public record Item(
            String cartItemId, String productId, String name, String imageUrl,
            Integer price, Integer discountPrice, int quantity,
            @Schema(description = "판매가 × 수량 (품절이어도 계산)") long amount,
            boolean soldOut
    ) {}
}
