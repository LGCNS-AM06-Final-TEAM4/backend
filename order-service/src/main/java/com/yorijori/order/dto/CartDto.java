package com.yorijori.order.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 장바구니 API 요청·응답 (팀 API 명세서 v1.0). ID는 모두 문자열. ORD-001은 AddCartItem*, ORD-004는 CartView. */
public final class CartDto {

    private CartDto() {}

    // ---------------------------------------------------------------- API-ORD-002
    @Schema(description = "API-ORD-002 요청")
    public record AddCombinationRequest(
            @Schema(description = "AI_COMBINATION | FEED | SAVED_COMBINATION | PURCHASED_COMBINATION "
                    + "(PURCHASED_COMBINATION: 결제만 하고 저장하지 않은 조합, C-01. 장바구니에는 REORDER로 보인다)",
                    example = "AI_COMBINATION")
            @NotNull(message = "필수 값이에요.")
            @Pattern(regexp = "AI_COMBINATION|FEED|SAVED_COMBINATION|PURCHASED_COMBINATION",
                    message = "AI_COMBINATION, FEED, SAVED_COMBINATION, PURCHASED_COMBINATION 중 하나여야 해요.")
            String sourceType,
            @Schema(description = "조합 ID(cmb_…), 피드 ID, 저장 조합 ID, 구매 조합 ID(purchaseCombinationId)", example = "cmb_9c10")
            @NotBlank(message = "필수 값이에요.") @Size(max = 64)
            String sourceId,
            @Schema(description = "알레르기 경고를 사용자가 확인했는지 (기본 false, AI 조합만 확인)", example = "false")
            Boolean allergyWarningConfirmed
    ) {
        public boolean confirmed() {
            return Boolean.TRUE.equals(allergyWarningConfirmed);
        }
    }

    @Schema(description = "API-ORD-002 응답")
    public record AddCombinationResponse(
            @Schema(description = "장바구니 조합 ID (= entry_id)", example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String cartCombinationId,
            @Schema(example = "캠핑 바비큐 4인") String title,
            @Schema(description = "담은 상품 줄 수 (품절 포함)", example = "6") int itemCount,
            @Schema(description = "장바구니 배지 수: 일반 상품 행·조합 묶음을 각 1개로 셈 (품절 포함, 수량·구성품은 안 더함, ORD-005와 같음)", example = "4") int cartCount
    ) {}

    // ---------------------------------------------------------------- API-ORD-003
    @Schema(description = "API-ORD-003 응답")
    public record ReorderResponse(
            @Schema(description = "일반 상품으로 담은 줄 수 (품절로 빠졌던 상품 포함)", example = "2") int addedItemCount,
            @Schema(description = "다시 담은 조합 묶음 수 (REORDER)", example = "1") int addedCombinationCount,
            @Schema(description = "담은 줄 중 지금 품절인 줄 수", example = "1") int soldOutCount,
            @Schema(description = "장바구니 배지 수: 일반 상품 행·조합 묶음을 각 1개로 셈 (품절 포함, 수량·구성품은 안 더함, ORD-005와 같음)", example = "3") int cartCount
    ) {}

    // ---------------------------------------------------------------- API-ORD-005
    public record CountResponse(@Schema(description = "장바구니 배지 수: 일반 상품 행·조합 묶음을 각 1개로 셈 (품절 포함, 수량·구성품은 안 더함)", example = "3") int count) {}

    // ---------------------------------------------------------------- API-ORD-006
    public record ChangeQuantityRequest(
            @Schema(description = "바꿀 수량 (1 이상, 최대 99)", example = "3")
            @NotNull(message = "필수 값이에요.")
            Integer quantity
    ) {}

    @Schema(description = "API-ORD-006 응답")
    public record ChangeQuantityResponse(
            String cartItemId,
            @Schema(example = "3") int quantity,
            @Schema(description = "판매가 × 수량", example = "44700") long amount,
            @Schema(description = "조합 안 상품이면 그 조합 ID, 일반 상품이면 null") String cartCombinationId,
            @Schema(description = "조합 안 상품이면 그 조합의 결제 금액(품절 제외 합), 일반 상품이면 null", example = "72180")
            Long combinationAmount
    ) {}

    // ---------------------------------------------------------------- API-ORD-007·010·011 공통 요청
    @Schema(description = "체크박스로 고른 항목. 일반 상품은 cartItemIds, 조합은 cartCombinationIds. "
            + "조합 체크박스가 안의 상품 전부의 선택을 정한다 (체크 해제 = 목록에서 뺌, 장바구니에는 남음). 조합 안 상품 ID는 넣지 않는다")
    public record SelectionRequest(
            @Schema(description = "일반 상품의 cartItemId 목록 (ORD-004 items[].cartItemId)", example = "[\"0193f2a4-5b6c-7d8e-9f01-23456789abcd\"]")
            @Size(max = 200)
            List<@NotBlank @Size(max = 64) String> cartItemIds,
            @Schema(description = "조합의 cartCombinationId 목록 (ORD-004 combinations[].cartCombinationId)",
                    example = "[\"0193f2a4-5b6c-7d8e-9f01-23456789abcd\"]")
            @Size(max = 200)
            List<@NotBlank @Size(max = 64) String> cartCombinationIds
    ) {
        public List<String> itemIds() {
            return cartItemIds == null ? List.of()
                    : cartItemIds.stream().filter(java.util.Objects::nonNull).map(String::trim).distinct().toList();
        }

        public List<String> combinationIds() {
            return cartCombinationIds == null ? List.of()
                    : cartCombinationIds.stream().filter(java.util.Objects::nonNull).map(String::trim).distinct().toList();
        }

        public boolean isEmpty() {
            return itemIds().isEmpty() && combinationIds().isEmpty();
        }
    }

    // ---------------------------------------------------------------- API-ORD-007
    @Schema(description = "API-ORD-007 응답")
    public record SelectionSummaryResponse(
            @Schema(description = "선택한 상품 줄 수 (조합은 안의 줄 수만큼)", example = "7") int selectedCount,
            @Schema(description = "장바구니 전체 상품 줄 수", example = "7") int totalCount,
            @Schema(description = "결제 대상(품절 제외) 줄의 수량 합", example = "10") int payableQuantity,
            @Schema(description = "결제 대상 금액", example = "60180") long payableAmount,
            @Schema(description = "품절로 빠질 줄 수", example = "1") int excludedSoldOutCount
    ) {}

    // ---------------------------------------------------------------- API-ORD-010
    @Schema(description = "API-ORD-010 응답")
    public record BatchDeleteResponse(
            @Schema(description = "지운 일반 상품 수", example = "1") int deletedItemCount,
            @Schema(description = "지운 조합 수", example = "1") int deletedCombinationCount,
            @Schema(description = "장바구니 배지 수: 일반 상품 행·조합 묶음을 각 1개로 셈 (품절 포함, 수량·구성품은 안 더함, ORD-005와 같음)", example = "1") int cartCount
    ) {}
}
