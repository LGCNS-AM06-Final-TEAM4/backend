package com.yorijori.order.controller;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.order.dto.InternalDto;
import com.yorijori.order.service.InternalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 4. 내부 API (팀 API 명세서 v1.0): API-ORD-I01~I05. 메서드는 API 번호 순서.
 * 다른 서비스가 부른다. 사용자는 경로의 {userId} (X-User-Id 헤더 아님). 실제로는 Gateway 밖에서 못 부르게 막는다.
 * API-ORD-I04만 사용자를 본문의 userId로 받는다.
 */
@RestController
@RequestMapping("/internal/v1")
public class InternalController {

    private final InternalService service;

    public InternalController(InternalService service) {
        this.service = service;
    }

    // ---------------------------------------------------------------- API-ORD-I01
    @Operation(summary = "API-ORD-I01 장바구니 담은 수·현재 수 조회",
            description = "preference-service가 탐색 종료 요약의 '장바구니에 담은 상품 수'를 받는다(호출측 FN-HOME-014). "
                    + "addedCount = 지금 남은 장바구니 묶음 중 since 이후 만든 것(cart_entry.created_at)의 수 — 근사값(DB-37): "
                    + "이미 담긴 상품의 수량 증가와 담았다가 지운 행은 안 센다. "
                    + "currentCount = 지금 장바구니 묶음 수(ORD-005와 같음). 둘 다 일반 상품 행·조합 묶음을 각 1개로 세고 품절 행 포함. "
                    + "since의 '+'는 %2B로 보낸다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "조회 성공 (장바구니가 없으면 0, 0)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "VALIDATION_ERROR (since 없음·형식 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @GetMapping("/users/{userId}/cart-additions/count")
    public ApiResponse<InternalDto.CartAdditionCount> cartAdditions(
            @Parameter(description = "사용자 ID", example = "42") @PathVariable String userId,
            @Parameter(description = "ISO-8601 시각 (필수). 탐색 시작 시각", required = true, example = "2026-12-17T15:00:00Z")
            @RequestParam(required = false) String since) {
        return ApiResponse.ok(service.cartAdditions(userId, since));
    }

    // ---------------------------------------------------------------- API-ORD-I02
    @Operation(summary = "API-ORD-I02 구매 조합 구성 조회",
            description = "community-service가 게시 가능한 내 조합 목록과 실제 결제 구성·대표 이미지를 받는다(호출측 FN-COMM-005·008·017·022). "
                    + "게시할 때 구성·결제 단가·인원·상황을 복사해 간다. 결제 최신순. 구성은 결제한 줄(order_line) 그대로(품절로 빠진 상품 없음). "
                    + "shared=false면 아직 공유하지 않은 것만, true면 공유한 것만, 생략하면 전부(ORD-I04가 기록한 공유 상태 기준). "
                    + "없거나 탈퇴한 사용자는 200 빈 목록(order-service에는 회원 정보가 없음, community 합의).")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "조회 성공")
    @GetMapping("/users/{userId}/purchased-combinations")
    public ApiResponse<InternalDto.PurchasedCombinations> purchasedCombinations(
            @Parameter(description = "사용자 ID", example = "42") @PathVariable String userId,
            @Parameter(description = "이것만 (쉼표로 여러 개). 남의 것·없는 것은 빠진다") @RequestParam(required = false) List<String> purchaseCombinationIds,
            @Parameter(description = "false면 게시하지 않은 것만") @RequestParam(required = false) Boolean shared) {
        return ApiResponse.ok(service.purchasedCombinations(userId, purchaseCombinationIds, shared));
    }

    // ---------------------------------------------------------------- API-ORD-I03
    @Operation(summary = "API-ORD-I03 상품 구매 이력 확인",
            description = "combination-service가 대체 상품 후보 카드의 구매 이력 표시(purchasedBefore)를 위해 상품별 구매 여부를 확인한다(호출측 FN-CMB-021). "
                    + "일반 상품 결제와 조합 결제를 모두 본다(PAID만). 요청한 순서대로, 중복 ID는 한 번. 최대 100개.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "확인 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "TOO_MANY_IDS (100개 초과)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PostMapping("/users/{userId}/purchased-products/check")
    public ApiResponse<InternalDto.PurchasedProducts> purchasedProducts(
            @Parameter(description = "사용자 ID", example = "42") @PathVariable String userId,
            @RequestBody(required = false) InternalDto.PurchasedProductsRequest request) {
        return ApiResponse.ok(service.purchasedProducts(userId, request));
    }

    // ---------------------------------------------------------------- API-ORD-I04
    @Operation(summary = "API-ORD-I04 내 조합 공유 상태 반영",
            description = "community-service가 구매 조합을 피드로 게시한 뒤 공유 여부와 feedId를 기록한다(호출측 FN-COMM-005). "
                    + "ORD-025의 shared·feedId와 ORD-I02의 shared 필터에 쓰인다. 같은 요청을 다시 보내도 결과가 같다. "
                    + "이미 공유된 조합에 다른 feedId가 오면 바꾸지 않고, 200과 먼저 저장된 feedId를 준다(community 합의). "
                    + "community outbox는 5xx·타임아웃(과 401·408·429)만 다시 보내고 그 밖의 4xx는 멈춘다. "
                    + "테스트: pc_9001(사용자 42의 결제한 조합) / sc_s2001(결제하지 않은 저장 조합)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "반영 성공 (이미 공유됐으면 먼저 저장된 feedId)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "VALIDATION_ERROR (userId·feedId·sharedAt 없음, feedId 64자 초과, sharedAt 형식 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "FORBIDDEN (본인 조합 아님)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "MY_COMBINATION_NOT_FOUND (없는 ID, 탈퇴한 사용자)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "NOT_PURCHASED (결제하지 않은 조합)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PutMapping("/purchased-combinations/{purchaseCombinationId}/share")
    public ApiResponse<InternalDto.ShareResponse> share(
            @Parameter(description = "구매 조합 ID", example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") @PathVariable String purchaseCombinationId,
            @Valid @RequestBody InternalDto.ShareRequest request) {
        return ApiResponse.ok(service.share(purchaseCombinationId, request));
    }

    // ---------------------------------------------------------------- API-ORD-I05
    @Operation(summary = "API-ORD-I05 AI 조합의 내 조합 상태 조회",
            description = "combination-service가 AI 조합 상세(S-08, API-CMB-011)를 열 때 그 조합의 내 조합 상태를 받는다. "
                    + "C-01·나만의 조합 편집(ORD-021·024)에서 해제한 것도 '내 조합에 저장' / '저장됨' 버튼에 맞게 보여 주기 위해서다. "
                    + "saved_combination.source_combination_id = combinationId인 행. 여러 개면 가장 최근 수정한 것 [가정, DB-30 유일 제약 없음]. "
                    + "7일 지난 임시 저장은 없는 것으로 본다(ORD-023과 같은 기준). version = source_version(EVT-005 구독 후 실제 값). "
                    + "나만의 조합에서 지운 조합은 404가 아니라 saved=false, status=DELETED로 준다. "
                    + "savedStateAt = 저장 여부를 마지막으로 반영한 시각(EVT-005 SAVE의 occurredAt 또는 ORD-021·024 처리 시각). "
                    + "이보다 오래된 EVT-005 SAVE·UNSAVE는 반영하지 않는다(#258). combination은 자기 저장 요청 시각이 "
                    + "savedStateAt보다 나중이거나 savedStateAt이 null이면 아직 반영 전으로 본다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "조회 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "MY_COMBINATION_NOT_FOUND (아직 내 조합이 없음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @GetMapping("/users/{userId}/my-combinations/by-combination/{combinationId}")
    public ApiResponse<InternalDto.MyCombinationState> myCombinationState(
            @Parameter(description = "사용자 ID", example = "42") @PathVariable String userId,
            @Parameter(description = "AI 조합 ID", example = "cmb_s2001") @PathVariable String combinationId) {
        return ApiResponse.ok(service.myCombinationState(userId, combinationId));
    }
}
