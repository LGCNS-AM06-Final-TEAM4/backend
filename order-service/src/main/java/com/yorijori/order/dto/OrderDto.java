package com.yorijori.order.dto;

import com.yorijori.order.domain.ImageFallback;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 주문·결제 API 요청·응답 (팀 API 명세서 v1.0). 금액은 원 단위 정수, ID는 문자열. */
public final class OrderDto {

    private OrderDto() {}

    /** 결제에서 빠진 상품. reasonCode: SOLD_OUT(품절·판매 종료) | OUT_OF_STOCK(재고 부족, 재고 API 연동 이후). */
    public record ExcludedItem(
            @Schema(example = "5001731") String productId,
            @Schema(example = "5001731") String skuId,
            @Schema(example = "1") int quantity,
            @Schema(example = "SOLD_OUT") String reasonCode
    ) {}

    public record PurchasedCombinationRef(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String purchaseCombinationId,
            @Schema(example = "캠핑 바비큐 4인") String title
    ) {}

    // ---------------------------------------------------------------- API-ORD-011
    // 요청 본문은 장바구니 선택과 같다: cart.CartDto.SelectionRequest (cartItemIds, cartCombinationIds)

    @Schema(description = "API-ORD-011 응답 (결제 완료 화면 S-13)")
    public record CheckoutResponse(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String orderId,
            @Schema(description = "결제 시각", example = "2026-12-17T05:12:30Z") String orderedAt,
            @Schema(description = "결제 금액 (품절 제외)", example = "60180") long paidAmount,
            @Schema(description = "결제된 상품 줄 수", example = "6") int paidItemCount,
            @Schema(description = "품절 등으로 결제에서 빠진 상품") List<ExcludedItem> excludedItems,
            @Schema(description = "결제한 조합마다 만든 구매 조합 (일반 상품은 없음)")
            List<PurchasedCombinationRef> purchasedCombinations
    ) {}

    // ---------------------------------------------------------------- API-ORD-012
    @Schema(description = "API-ORD-012 요청: AI 조합 1개를 장바구니 없이 바로 결제한다")
    public record DirectCheckoutRequest(
            @Schema(description = "AI 조합 ID (combination-service)", example = "cmb_9c10",
                    requiredMode = Schema.RequiredMode.REQUIRED)
            @NotBlank(message = "필수 값이에요.") @Size(max = 64)
            String combinationId,

            @Schema(description = "알레르기 경고를 사용자가 확인했는지 (기본 false)", example = "false")
            Boolean allergyWarningConfirmed
    ) {
        public boolean confirmed() {
            return Boolean.TRUE.equals(allergyWarningConfirmed);
        }
    }

    @Schema(description = "API-ORD-012 응답 (결제 완료 화면 S-13)")
    public record DirectCheckoutResponse(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String orderId,
            @Schema(example = "2026-12-17T05:20:11Z") String orderedAt,
            @Schema(description = "결제 금액 (품절 제외)", example = "59380") long paidAmount,
            @Schema(description = "품절 등으로 결제에서 빠진 상품") List<ExcludedItem> excludedItems,
            @Schema(description = "이번 결제로 만든 구매 조합 ID", example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd")
            String purchaseCombinationId
    ) {}

    // ---------------------------------------------------------------- API-ORD-013
    @Schema(description = "API-ORD-013 응답: PAID 주문만, 최근 결제부터")
    public record OrderHistoryResponse(
            List<OrderHistoryItem> items,
            @Schema(description = "다음 페이지 요청에 cursor로 그대로 넣는 값. 마지막 페이지면 null") String nextCursor,
            boolean hasNext
    ) {}

    public record OrderHistoryItem(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String orderId,
            @Schema(description = "결제 시각 (paid_at)", example = "2026-12-17T05:20:11Z") String orderedAt,
            @Schema(example = "PAID") String status,
            @Schema(description = "이 항목 몫의 결제 금액 (주문 전체가 아님)", example = "43820") long paidAmount,
            @Schema(description = "이 항목의 결제된 상품 줄 수 (품절로 빠진 줄은 안 셈)", example = "2") int itemCount,
            @Schema(description = "조합 항목: 조합 이름. 일반 상품 항목: 첫 상품명 + 나머지가 있으면 \" 외 N건\"", example = "캠핑 바비큐 4인")
            String representativeName,
            @Schema(description = "조합 항목: 구매 조합 이미지(없으면 fallbackImageUrl과 같은 사진, 메인 먼저 사진이 있는 첫 상품). 일반 상품 항목: 첫 상품 이미지") String thumbnailUrl,
            @Schema(description = ImageFallback.DESCRIPTION) String fallbackImageUrl,
            @Schema(description = "항목 기준. PRODUCTS(이 주문의 일반 상품 묶음) → M-05a(ORD-014) | COMBINATION(조합 하나) → C-01(ORD-025 type=PURCHASED)",
                    example = "COMBINATION") String orderType,
            @Schema(description = "조합 항목만, 그 조합의 구매 조합 ID 1개 (PRODUCTS면 빈 목록)") List<String> purchaseCombinationIds
    ) {}

    // ---------------------------------------------------------------- API-ORD-014
    @Schema(description = "API-ORD-014 응답 (결제 완료 S-13, 주문 상세 M-05a). 상품 정보는 주문 당시 스냅숏(order_line)")
    public record OrderDetailResponse(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String orderId,
            @Schema(description = "결제 시각 (paid_at)", example = "2026-12-17T05:12:30Z") String orderedAt,
            @Schema(description = "외부에는 PAID만 나온다", example = "PAID") String status,
            @Schema(description = "PRODUCTS | COMBINATION", example = "PRODUCTS") String orderType,
            @Schema(description = "결제 금액 (품절 제외)", example = "60180") long paidAmount,
            @Schema(description = "결제된 상품 (조합 구성 상품 포함, 그룹 순서 → 줄 순서)") List<OrderItem> items,
            @Schema(description = "이 주문에서 만든 구매 조합 (일반 상품만 결제했으면 빈 목록)")
            List<PurchasedCombinationRef> purchasedCombinations
    ) {}

    public record OrderItem(
            @Schema(example = "5006021") String productId,
            @Schema(example = "5006021") String skuId,
            @Schema(example = "[돈마루] 한돈 삼겹살 2종 (냉장)") String name,
            @Schema(description = "옵션 없으면 null") String optionName,
            String imageUrl,
            @Schema(description = "결제 단가 (판매가)", example = "14760") long price,
            @Schema(example = "2") int quantity,
            @Schema(description = "단가 × 수량", example = "29520") long amount
    ) {}
}
