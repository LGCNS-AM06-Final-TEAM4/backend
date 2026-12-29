package com.yorijori.order.dto;

import com.yorijori.order.domain.ImageFallback;
import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 내부 API 요청·응답 (팀 API 명세서 v1.0). 다른 서비스가 부른다. 금액은 원 단위 정수, ID는 문자열. */
public final class InternalDto {

    private InternalDto() {}

    // ---------------------------------------------------------------- API-ORD-I01
    @Schema(description = "API-ORD-I01 응답")
    public record CartAdditionCount(
            @Schema(description = "since 이후 만든 장바구니 묶음 수 (일반 상품 행·조합 묶음 각 1개, 근사값 DB-37)", example = "2") int addedCount,
            @Schema(description = "지금 장바구니 묶음 수 (ORD-005와 같은 값)", example = "3") int currentCount
    ) {}

    // ---------------------------------------------------------------- API-ORD-I02
    @Schema(description = "API-ORD-I02 응답")
    public record PurchasedCombinations(List<PurchasedCombination> items) {}

    public record PurchasedCombination(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String purchaseCombinationId,
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String orderId,
            @Schema(example = "2026-12-18T06:27:42Z") String purchasedAt,
            String title,
            String imageUrl,
            @Schema(description = ImageFallback.DESCRIPTION) String fallbackImageUrl,
            @Schema(description = "인원 (없으면 null)", example = "4") Integer servings,
            @Schema(description = "상황 코드 (없으면 null)", example = "CAMPING") String situationCode,
            @Schema(description = "이 조합의 결제 금액 (품절로 빠진 상품 제외)", example = "89740") long paidAmount,
            List<PurchasedLine> items
    ) {}

    public record PurchasedLine(
            @Schema(example = "5006021") String productId,
            @Schema(example = "5006021") String skuId,
            @Schema(example = "2") int quantity,
            @Schema(description = "MAIN | SIDE", example = "MAIN") String role,
            @Schema(description = "결제 당시 상품명 (order_line 스냅숏)") String productName,
            @Schema(description = "결제 단가 (원)", example = "14760") long paidUnitPrice
    ) {}

    // ---------------------------------------------------------------- API-ORD-I03
    public record PurchasedProductsRequest(
            @Schema(description = "확인할 상품 ID (최대 100개)", example = "[\"5006021\", \"5000069\"]") List<String> productIds
    ) {}

    @Schema(description = "API-ORD-I03 응답")
    public record PurchasedProducts(List<PurchasedProduct> items) {}

    public record PurchasedProduct(
            @Schema(example = "5006021") String productId,
            boolean purchased,
            @Schema(description = "마지막으로 결제한 시각 (산 적 없으면 null)", example = "2026-12-18T06:27:42Z") String lastPurchasedAt
    ) {}

    // ---------------------------------------------------------------- API-ORD-I04
    public record ShareRequest(
            @Schema(description = "게시한 사용자 ID", example = "42") @NotBlank(message = "필수 값이에요.") String userId,
            @Schema(description = "게시한 피드 ID", example = "553") @NotBlank(message = "필수 값이에요.")
            @Size(max = 64, message = "64자까지 쓸 수 있어요.") String feedId,
            @Schema(description = "게시 시각 (ISO-8601)", example = "2026-12-18T08:00:00Z")
            @NotBlank(message = "필수 값이에요.") String sharedAt
    ) {}

    @Schema(description = "API-ORD-I04 응답")
    public record ShareResponse(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String purchaseCombinationId,
            boolean shared,
            @Schema(description = "지금 저장된 피드 ID", example = "553") String feedId
    ) {}

    // ---------------------------------------------------------------- API-ORD-I05
    @Schema(description = "API-ORD-I05 응답")
    public record MyCombinationState(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String savedCombinationId,
            boolean saved,
            @Schema(description = "DRAFT | SAVED | DELETED (DELETED = 사용자가 나만의 조합에서 지움, saved=false)",
                    example = "SAVED") String status,
            @Schema(description = "마지막으로 반영한 EVT-005 버전 (saved_combination.source_version)", example = "3") long version,
            @Schema(description = "저장 여부(저장·삭제)를 마지막으로 반영한 시각, ISO-8601 UTC. EVT-005 SAVE는 그 이벤트의 occurredAt, "
                    + "삭제(ORD-021·024)는 처리한 시각. 저장 여부를 바꾼 적 없으면 null (#258: combination은 자기 저장 요청 시각이 "
                    + "이보다 나중이거나 null이면 아직 반영 전으로 본다)", example = "2026-12-28T04:00:00Z", nullable = true)
            String savedStateAt
    ) {}
}
