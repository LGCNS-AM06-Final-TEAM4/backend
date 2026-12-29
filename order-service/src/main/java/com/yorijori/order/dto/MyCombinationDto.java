package com.yorijori.order.dto;

import com.yorijori.order.domain.ImageFallback;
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
            @Schema(description = ImageFallback.DESCRIPTION) String fallbackImageUrl,
            @Schema(description = "구성 상품 줄 수 (품절 포함)", example = "3") int itemCount,
            @Schema(description = "지금 판매가(할인가 우선) × 수량, 품절 제외", example = "42790") long totalAmount,
            @Schema(example = "2026-12-17T00:36:25Z") String savedAt,
            @Schema(description = "이 조합을 결제한 적이 있는지 [가정: 이 저장 조합·같은 AI 조합을 결제했거나, 결제한 조합을 저장한 것이면 true]")
            boolean purchased,
            @Schema(description = "이어진 구매 조합 중 커뮤니티에 공유한 것이 있는지. 선택 삭제 모달 문구에 쓴다 (M-04b-1)")
            boolean shared
    ) {}

    @Schema(description = "임시 저장 탭(tab=DRAFT) 항목")
    public record DraftItem(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String savedCombinationId,
            @Schema(description = "AI 조합 ID. 누르면 S-08(API-CMB-011)에서 이어서 수정. 결제한 피드 조합 등 AI 조합이 없으면 null", example = "cmb_9c10")
            String combinationId,
            String title,
            String imageUrl,
            @Schema(description = ImageFallback.DESCRIPTION) String fallbackImageUrl,
            int itemCount,
            long totalAmount,
            @Schema(description = "마지막 수정 시각", example = "2026-12-14T00:36:25Z") String updatedAt,
            @Schema(description = "임시 저장이 시작된 시각 + 7일. 수정해도 안 바뀜 (FN-CMB-049)", example = "2026-12-21T00:36:25Z")
            String expiresAt
    ) {}

    // ---------------------------------------------------------------- API-ORD-021
    public record SavedRequest(
            @Schema(description = "true 내 조합에 저장, false 조합 삭제 (C-01 더보기 > 조합 삭제). 삭제하면 임시 저장 탭에도 안 보인다",
                    example = "false", requiredMode = Schema.RequiredMode.REQUIRED)
            @NotNull(message = "필수 값이에요.") Boolean saved
    ) {}

    @Schema(description = "API-ORD-021 응답")
    public record SavedResponse(
            @Schema(example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String myCombinationId,
            @Schema(example = "SAVED") String type,
            @Schema(description = "저장하거나 삭제한 저장 조합 ID. PURCHASED에서 이어진 저장 조합이 없고 saved=false면 null",
                    example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") String savedCombinationId,
            boolean saved,
            @Schema(description = "SAVED | DELETED (type=SAVED) / PURCHASED (type=PURCHASED) (잠정)", example = "DELETED")
            String status
    ) {}

    // ---------------------------------------------------------------- API-ORD-024
    public record BatchUnsaveRequest(
            @Schema(description = "삭제할 저장 조합 ID(ORD-023 저장 탭의 savedCombinationId, 1개 이상). "
                    + "전부 본인 것이어야 하고, 하나라도 없거나 남의 것이면 아무것도 안 지운다. "
                    + "필드 이름은 C-01·M-04 프론트 문서 제안(myCombinationIds)으로 확정",
                    example = "[\"0193f2a4-5b6c-7d8e-9f01-23456789abcd\"]")
            @Size(max = 200) List<@NotBlank @Size(max = 64) String> myCombinationIds
    ) {}

    @Schema(description = "API-ORD-024 응답 (M-04 선택 삭제)")
    public record BatchUnsaveResponse(
            @Schema(description = "이번에 삭제한 개수 (이미 삭제된 것은 안 셈). 이름은 화면 호환을 위해 그대로 둔다", example = "1") int unsavedCount,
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
            @Schema(description = "헤더 버튼: true 더보기(조합 삭제) / false 내 조합에 저장. C-01에는 저장됨 버튼이 없다") boolean saved,
            @Schema(description = "결제한 적이 있는지. PURCHASED는 항상 true, SAVED는 이어진 구매 조합이 있으면 true [가정]")
            boolean purchased,
            @Schema(description = "이어진 구매 조합 ID. 공유하기(/community/new)에 쓴다. 공유했으면 공유한 것, 아니면 최근 결제한 것. 결제 안 했으면 null")
            String purchaseCombinationId,
            @Schema(description = "결제 시각 (purchaseCombinationId의 것). 결제 안 했으면 null") String purchasedAt,
            @Schema(description = "커뮤니티 공유 여부 (ORD-I04가 기록). SAVED도 이어진 구매 조합을 공유했으면 true") boolean shared,
            @Schema(description = "공유한 피드 ID. 공유 안 했으면 null. 작성자·좋아요 수는 이 ID로 API-COM-002") String feedId,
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
