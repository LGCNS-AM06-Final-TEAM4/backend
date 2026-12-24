package com.yorijori.order.controller;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.order.config.CurrentUser;
import com.yorijori.order.dto.CartDto;
import com.yorijori.order.dto.OrderDto;
import com.yorijori.order.service.CheckoutService;
import com.yorijori.order.service.OrderQueryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

/**
 * 2. 주문·결제 API (팀 API 명세서 v1.0): API-ORD-011~014 (026 주문 내역 삭제는 12-18 팀 명세에서 폐기). 메서드는 API 번호 순서.
 * API-ORD-003 다시 담기는 주소가 /orders/... 이지만 장바구니 API라 CartController에 있다.
 * Swagger 묶음·순서는 summary 맨 앞의 "API-ORD-번호"로 정해진다 (common/SwaggerOrderConfig).
 */
@RestController
@RequestMapping("/api/v1/orders")
public class OrderController {

    static final String USER_HEADER_DESC = "로그인 사용자 ID(문자열). 실제로는 Gateway가 넣는다. "
            + "로컬 테스트에서는 비워 두면 기본 사용자(auth.default-user-id, 42)로 처리";

    private final CheckoutService checkoutService;
    private final OrderQueryService queryService;
    private final CurrentUser currentUser;

    public OrderController(CheckoutService checkoutService, OrderQueryService queryService,
                           CurrentUser currentUser) {
        this.checkoutService = checkoutService;
        this.queryService = queryService;
        this.currentUser = currentUser;
    }

    // ---------------------------------------------------------------- API-ORD-011
    @Operation(summary = "API-ORD-011 장바구니 결제",
            description = "체크한 일반 상품(cartItemIds)과 조합(cartCombinationIds, 묶음 단위)을 모의 결제한다. 체크 해제한 조합·상품은 결제하지 않고 장바구니에 남는다. 지금 가격·품절을 상품 서비스에서 다시 확인하고, "
                    + "품절 상품은 빼고 결제한다(excludedItems). 조합 묶음마다 구매 조합을 만든다. "
                    + "결제한 묶음은 품절 줄까지 장바구니에서 지운다. 같은 Idempotency-Key로 다시 보내면 처음 응답을 그대로 준다. "
                    + "공개 결제는 재고를 바꾸지 않아 재고 결과를 NOT_APPLIED로 기록한다. "
                    + "inventory-test 프로필(격리 검증 전용)에서만 상품 서비스 재고 API(API-CAT-I04)로 예약 → 모의 결제 → 확정/해제하며, "
                    + "이때 SKU 1종 주문만 받고 재고 부족은 409 INSUFFICIENT_STOCK, X-Mock-Payment: FAIL이면 재고를 해제하고 402 PAYMENT_FAILED [제안].")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "결제 완료 (같은 키 재요청도 201, 주문은 1건)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "EMPTY_SELECTION (둘 다 비었음) / VALIDATION_ERROR (Idempotency-Key 없음, 장바구니에 없는 ID)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "NOTHING_PAYABLE (모두 품절) / COMMAND_IN_PROGRESS (같은 키 처리 중) / CART_CHANGED [제안] (결제 중 고른 묶음이 바뀜)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "422", description = "COMMAND_PAYLOAD_MISMATCH (같은 키에 다른 본문)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE (상품 서비스 응답 없음. 결제는 대신 값으로 하지 않는다)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<OrderDto.CheckoutResponse> checkoutCart(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Parameter(description = "중복 결제 방지 키 (uuid). 결제 버튼을 누를 때마다 새로 만들고, 응답을 못 받아 다시 보낼 때만 같은 값을 쓴다",
                    required = true, example = "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f")
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CartDto.SelectionRequest request) {
        return ApiResponse.ok(checkoutService.checkoutCart(currentUser.resolve(userId), idempotencyKey, request));
    }

    // ---------------------------------------------------------------- API-ORD-012
    @Operation(summary = "API-ORD-012 조합 바로 구매",
            description = "AI 조합 상세(S-08)의 \"바로 구매\". 장바구니를 거치지 않고 그 조합만 모의 결제한다(구성은 API-CMB-I01). "
                    + "장바구니는 바뀌지 않는다. 품절 상품은 빼고 결제하고, 구매 조합을 1개 만든다. "
                    + "알레르기 경고가 있으면 allergyWarningConfirmed=true가 필요하다. 재고 처리는 ORD-011과 같다. "
                    + "테스트: cmb_9c10(품절 1) / cmb_a3001(알레르기 경고) / cmb_o7001(남의 조합)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "결제 완료 (같은 키 재요청도 201, 주문은 1건)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "VALIDATION_ERROR (Idempotency-Key·combinationId 없음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "FORBIDDEN (남의 조합)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "SOURCE_NOT_FOUND (없는 조합)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "ALLERGY_CONFIRM_REQUIRED / NOTHING_PAYABLE / COMMAND_IN_PROGRESS",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "422", description = "COMMAND_PAYLOAD_MISMATCH (같은 키에 다른 본문)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE (상품·조합 서비스 응답 없음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PostMapping("/direct")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<OrderDto.DirectCheckoutResponse> checkoutDirect(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Parameter(description = "중복 결제 방지 키 (uuid). 바로 구매 버튼을 누를 때마다 새로 만든다",
                    required = true, example = "1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d")
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody OrderDto.DirectCheckoutRequest request) {
        return ApiResponse.ok(checkoutService.checkoutDirect(currentUser.resolve(userId), idempotencyKey, request));
    }

    // ---------------------------------------------------------------- API-ORD-013
    @Operation(summary = "API-ORD-013 주문 내역 조회",
            description = "결제 완료(PAID) 주문을 최근 결제부터 보여 준다. 같은 주문도 항목별로 나눈다: 일반 상품 묶음 1개 + 조합마다 1개 "
                    + "(같은 주문 안은 일반 상품 → 조합 순 [가정]). paidAmount·itemCount는 그 항목 몫. "
                    + "orderType으로 상세 화면을 고른다(PRODUCTS → ORD-014 orderId, COMBINATION → ORD-025 purchaseCombinationIds[0]). size는 항목 수. "
                    + "다음 페이지는 응답의 nextCursor를 cursor로 그대로 보낸다. 마이페이지 최근 주문은 size=1.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "조회 성공 (주문이 없으면 items: [])")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "VALIDATION_ERROR (size가 1~50 밖, cursor 형식 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @GetMapping
    public ApiResponse<OrderDto.OrderHistoryResponse> getHistory(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Parameter(description = "이전 응답의 nextCursor (첫 페이지는 비움)")
            @RequestParam(required = false) String cursor,
            @Parameter(description = "한 번에 볼 주문 수 (기본 20, 최대 50)", example = "20")
            @RequestParam(required = false) Integer size) {
        return ApiResponse.ok(queryService.getHistory(currentUser.resolve(userId), cursor, size));
    }

    // ---------------------------------------------------------------- API-ORD-014
    @Operation(summary = "API-ORD-014 주문 결과·상세 조회",
            description = "결제 완료 화면(S-13)과 개별 상품 주문 상세(M-05a). 상품명·옵션명·이미지·단가는 주문 당시 스냅숏(order_line). "
                    + "PAID 주문만 보이고, 처리 중(PENDING)·실패(FAILED) 주문은 404. "
                    + "테스트: ord_9001(내 주문) / ord_9002(남의 주문 → 403) / ord_9003(PENDING → 404)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "조회 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "FORBIDDEN (남의 주문)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "ORDER_NOT_FOUND (없는 주문, PAID가 아닌 주문)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @GetMapping("/{orderId}")
    public ApiResponse<OrderDto.OrderDetailResponse> getResult(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Parameter(description = "주문 ID (ORD-011·012 응답의 orderId)", example = "0193f2a4-5b6c-7d8e-9f01-23456789abcd")
            @PathVariable String orderId) {
        return ApiResponse.ok(queryService.getResult(currentUser.resolve(userId), orderId));
    }
}
