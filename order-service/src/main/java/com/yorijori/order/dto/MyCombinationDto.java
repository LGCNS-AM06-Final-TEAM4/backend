package com.yorijori.order.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 내 조합 API 요청·응답 (팀 API 명세서 v1.0 API-ORD-021·023~025). 금액은 원 단위 정수. */
public final class MyCombinationDto {

    private MyCombinationDto() {}

    // ---------------------------------------------------------------- API-ORD-023
    @Schema(description = "API-ORD-023 응답. items 모양은 tab에 따라 다르다 (SAVED → SavedItem, DRAFT → DraftItem)")
    public record ListResponse(
            @Schema(description = "이 탭의 전체 개수 (마이페이지 카드 숫자)", example = "1") int totalCount,
            List<?> items,
            @Schema(description = "다음 페이지 요청에 cursor로 그대로 넣는 값. 마지막 페이지면 null") String nextCursor,
            boolean hasNext
    ) {}

    @Schema(description = "저장한 조합 탭(tab=SAVED) 항목")
    public record SavedItem(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String savedCombinationId,
            @Schema(example = "주말 파스타 2인") String title,
            String imageUrl,
            @Schema(description = "구성 상품 줄 수 (품절 포함)", example = "3") int itemCount,
            @Schema(description = "지금 판매가(할인가 우선) × 수량, 품절 제외", example = "42790") long totalAmount,
            @Schema(example = "2026-12-17T09:36:25+09:00") String savedAt,
            @Schema(description = "이 조합을 결제한 적이 있는지 [가정: 이 저장 조합 또는 같은 AI 조합을 결제한 PAID 주문이 있으면 true]")
            boolean purchased
    ) {}

    @Schema(description = "임시 저장 탭(tab=DRAFT) 항목")
    public record DraftItem(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String savedCombinationId,
            @Schema(description = "AI 조합 ID. 누르면 S-08(API-CMB-011)에서 이어서 수정. 결제한 피드 조합 등 AI 조합이 없으면 null", example = "cmb_9c10")
            String combinationId,
            String title,
            String imageUrl,
            int itemCount,
            long totalAmount,
            @Schema(description = "마지막 수정 시각", example = "2026-12-14T09:36:25+09:00") String updatedAt,
            @Schema(description = "임시 저장이 시작된 시각 + 7일. 수정해도 안 바뀜 (FN-CMB-049)", example = "2026-12-21T09:36:25+09:00")
            String expiresAt
    ) {}

    // ---------------------------------------------------------------- API-ORD-021
    public record SavedRequest(
            @Schema(description = "true 저장, false 저장 취소", example = "false", requiredMode = Schema.RequiredMode.REQUIRED)
            @NotNull(message = "필수 값이에요.") Boolean saved
    ) {}

    @Schema(description = "API-ORD-021 응답")
    public record SavedResponse(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String myCombinationId,
            @Schema(example = "SAVED") String type,
            @Schema(description = "저장 표시가 붙은 저장 조합 ID. PURCHASED에서 이어진 저장 조합이 없고 saved=false면 null",
                    example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String savedCombinationId,
            boolean saved,
            @Schema(description = "DRAFT | SAVED | PURCHASED (잠정)", example = "DRAFT") String status
    ) {}

    // ---------------------------------------------------------------- API-ORD-024
    public record BatchUnsaveRequest(
            @Schema(description = "저장 해제할 저장 조합 ID (1개 이상)", example = "[\"0193f2a4-5b6c-7d8e-9f01-23456789abcd\"]")
            @Size(max = 200) List<@NotBlank @Size(max = 64) String> savedCombinationIds
    ) {}

    @Schema(description = "API-ORD-024 응답")
    public record BatchUnsaveResponse(
            @Schema(description = "실제로 해제한 개수 (이미 해제된 것은 안 셈)", example = "1") int unsavedCount,
            @Schema(description = "남은 저장한 조합 수 (탭 숫자 갱신)", example = "0") int totalCount
    ) {}

    // ---------------------------------------------------------------- API-ORD-025
    @Schema(description = "API-ORD-025 응답 (C-01 저장·구매 조합 상세)")
    public record DetailResponse(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String myCombinationId,
            @Schema(example = "SAVED") String type,
            String title,
            String imageUrl,
            @Schema(description = "DRAFT | SAVED | PURCHASED (잠정)", example = "SAVED") String status,
            @Schema(description = "헤더 버튼: true 저장됨 / false 내 조합에 저장") boolean saved,
            @Schema(description = "결제한 조합(PURCHASED)만") String purchasedAt,
            @Schema(description = "커뮤니티 공유 여부 (ORD-I04가 기록). SAVED는 항상 false") boolean shared,
            @Schema(description = "공유한 피드 ID. 공유 안 했으면 null") String feedId,
            @Schema(example = "3") int itemCount,
            @Schema(description = "지금 판매가(할인가 우선) × 수량 합, 품절 제외", example = "42790") long totalAmount,
            @Schema(example = "0") int soldOutCount,
            List<DetailItem> items
    ) {}

    public record DetailItem(
            @Schema(example = "5032140") String productId,
            String name,
            String imageUrl,
            @Schema(description = "정가", example = "11900") Integer price,
            @Schema(description = "할인가 (없으면 null)", example = "10710") Integer discountPrice,
            @Schema(example = "1") int quantity,
            @Schema(description = "판매가(할인가 우선) × 수량", example = "10710") long amount,
            boolean soldOut
    ) {}
}
