package com.yorijori.order.controller;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.order.config.CurrentUser;
import com.yorijori.order.dto.MyCombinationDto;
import com.yorijori.order.service.MyCombinationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

/**
 * 3. 내 조합 API (팀 API 명세서 v1.0): API-ORD-021·023~025. 메서드는 API 번호 순서.
 * 저장한 조합·임시 저장 조합은 saved_combination, 결제한 조합은 purchased_combination.
 */
@RestController
@RequestMapping("/api/v1/my-combinations")
public class MyCombinationController {

    private static final String USER_HEADER_DESC = "로그인 사용자 ID(문자열). 실제로는 Gateway가 넣는다. "
            + "로컬 테스트에서는 비워 두면 기본 사용자(auth.default-user-id, 42)로 처리";

    private final MyCombinationService service;
    private final CurrentUser currentUser;

    public MyCombinationController(MyCombinationService service, CurrentUser currentUser) {
        this.service = service;
        this.currentUser = currentUser;
    }

    // ---------------------------------------------------------------- API-ORD-021
    @Operation(summary = "API-ORD-021 내 조합 저장·삭제",
            description = "C-01 헤더의 '내 조합에 저장'(saved=true)과 더보기 > 조합 삭제(saved=false). "
                    + "saved=false는 나만의 조합에서 삭제한다: 저장한 조합·임시 저장 탭 어디에도 안 보이고 되돌릴 수 없다. "
                    + "주문 내역과 커뮤니티 글은 그대로 남는다. 같은 요청을 다시 보내도 결과가 같다(이미 삭제된 조합도 200). "
                    + "type=PURCHASED: 구매 조합에는 저장 표시가 없어 이어진 저장 조합으로 표시하고, 없으면(삭제했던 경우 포함) 결제한 구성으로 새로 만든다 [가정]. "
                    + "하나의 상황에는 조합 하나만 저장한다: 저장하면 같은 상황으로 저장돼 있던 다른 조합은 저장 해제된다(임시 저장 탭) [가정]. "
                    + "단 상황 값이 없는 조합(결제·피드에서 와 situationKey가 GENERAL)끼리는 서로 밀어내지 않는다 [가정]. "
                    + "AI 조합 상세(S-08)의 저장은 이 API가 아니라 API-CMB-018 → EVT-005. "
                    + "테스트: sc_s2001(저장) / sc_u2002(해제) / sc_o7001(남의 것) / pc_9001(결제한 조합)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "반영 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "VALIDATION_ERROR (type 없음·잘못된 값, saved 없음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "FORBIDDEN (남의 조합)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "MY_COMBINATION_NOT_FOUND (없는 ID, type과 ID 종류가 안 맞음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PutMapping("/{myCombinationId}/saved")
    public ApiResponse<MyCombinationDto.SavedResponse> setSaved(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Parameter(description = "type=SAVED면 savedCombinationId, PURCHASED면 purchaseCombinationId", example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd")
            @PathVariable String myCombinationId,
            @Parameter(description = "SAVED | PURCHASED", required = true, example = "SAVED") @RequestParam(required = false) String type,
            @Valid @RequestBody MyCombinationDto.SavedRequest request) {
        return ApiResponse.ok(service.setSaved(currentUser.resolve(userId), myCombinationId, type, request.saved()));
    }

    // ---------------------------------------------------------------- API-ORD-023
    @Operation(summary = "API-ORD-023 나만의 조합 목록 조회",
            description = "마이 › 나만의 조합(M-04)을 저장한 조합(tab=SAVED) / 임시 저장(tab=DRAFT) 탭으로 나눠 최근 것부터 보여 준다. "
                    + "금액(totalAmount)은 지금 판매가 × 수량, 품절 제외. "
                    + "SAVED 항목: savedCombinationId, title, imageUrl, itemCount, totalAmount, savedAt, purchased, shared(선택 삭제 모달 문구용). "
                    + "DRAFT 항목: savedCombinationId, combinationId(S-08에서 이어서 수정), title, imageUrl, itemCount, totalAmount, updatedAt, expiresAt. "
                    + "임시 저장은 시작된 시각부터 7일이 지나면 목록에서 빠진다(수정해도 만료 시각은 그대로, FN-CMB-049). 개수 제한은 없다(팀 결정). "
                    + "저장했던 조합은 임시 저장으로 돌아오지 않는다: ORD-021·024로 삭제한 조합은 어느 탭에도 없다(S-08에는 저장 해제가 없다). "
                    + "마이페이지 카드는 tab=SAVED&size=3, 이벤트 제안 배너(S-06a)는 tab=DRAFT&size=1.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "조회 성공 (없으면 items: [], totalCount 0)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "VALIDATION_ERROR (잘못된 tab, size가 1~50 밖, cursor 형식 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @GetMapping
    public ApiResponse<MyCombinationDto.ListResponse> list(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Parameter(description = "SAVED(기본) | DRAFT", example = "SAVED") @RequestParam(required = false) String tab,
            @Parameter(description = "이전 응답의 nextCursor (첫 페이지는 비움)") @RequestParam(required = false) String cursor,
            @Parameter(description = "한 번에 볼 개수 (기본 20, 최대 50)", example = "20")
            @RequestParam(required = false) Integer size) {
        return ApiResponse.ok(service.list(currentUser.resolve(userId), tab, cursor, size));
    }

    // ---------------------------------------------------------------- API-ORD-024
    @Operation(summary = "API-ORD-024 나만의 조합 선택 삭제",
            description = "M-04 저장한 조합 탭 편집 모드에서 고른 조합을 한 번에 삭제한다. 임시 저장 탭에도 안 보인다. "
                    + "주문 내역과 커뮤니티 글은 그대로 남는다. 전부 삭제하거나 아무것도 안 바꾼다: "
                    + "없는 ID나 남의 조합이 하나라도 있으면 아무것도 바꾸지 않는다 [가정]. "
                    + "이미 삭제된 조합은 오류 없이 unsavedCount(이번에 삭제한 개수)에서 뺀다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "삭제 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "EMPTY_SELECTION (선택 없음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "FORBIDDEN (남의 조합이 섞임) [가정]",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "MY_COMBINATION_NOT_FOUND (없는 ID가 섞임) [가정]",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PostMapping("/batch-unsave")
    public ApiResponse<MyCombinationDto.BatchUnsaveResponse> batchUnsave(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Valid @RequestBody MyCombinationDto.BatchUnsaveRequest request) {
        return ApiResponse.ok(service.batchUnsave(currentUser.resolve(userId), request));
    }

    // ---------------------------------------------------------------- API-ORD-025
    @Operation(summary = "API-ORD-025 저장·구매 조합 상세 조회",
            description = "C-01. 저장한 조합(type=SAVED) 또는 결제한 조합(type=PURCHASED)의 이름·이미지·구성 상품·수량·지금 판매가·합계. "
                    + "합계는 지금 가격으로 다시 계산하고 품절은 뺀다. 결제한 조합은 결제한 실제 구성(품절로 빠진 상품 없음)과 purchasedAt. "
                    + "purchased·purchaseCombinationId·shared·feedId: 결제한 조합이면 그 값. 저장한 조합도 결제한 기록이 이어져 있으면 채운다 "
                    + "(공유하기 버튼은 purchaseCombinationId, 작성자·좋아요 수는 feedId로 API-COM-002). 삭제한 조합은 404. "
                    + "테스트: sc_s2001?type=SAVED / pc_9001?type=PURCHASED / sc_o7001(남의 것)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "조회 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "VALIDATION_ERROR (type 없음·잘못된 값)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "FORBIDDEN (남의 조합)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "MY_COMBINATION_NOT_FOUND (없는 ID, type과 ID 종류가 안 맞음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @GetMapping("/{myCombinationId}")
    public ApiResponse<MyCombinationDto.DetailResponse> detail(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Parameter(description = "저장 조합 ID 또는 구매 조합 ID", example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd") @PathVariable String myCombinationId,
            @Parameter(description = "SAVED | PURCHASED", required = true, example = "SAVED") @RequestParam(required = false) String type) {
        return ApiResponse.ok(service.detail(currentUser.resolve(userId), myCombinationId, type));
    }
}
