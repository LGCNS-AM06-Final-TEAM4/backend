package com.yorijori.order.controller;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.order.config.CurrentUser;
import com.yorijori.order.dto.AddCartItemRequest;
import com.yorijori.order.dto.AddCartItemResponse;
import com.yorijori.order.dto.CartDto;
import com.yorijori.order.dto.CartView;
import com.yorijori.order.service.CartService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

/**
 * 1. 장바구니 API (팀 API 명세서 v1.0): API-ORD-001~010. 메서드는 API 번호 순서.
 * API-ORD-003 다시 담기는 주소가 /api/v1/orders/... 이지만 명세상 장바구니 API라서 여기에 둔다
 * (그래서 클래스 주소는 /api/v1, 메서드마다 /cart/... 를 쓴다).
 * Swagger 묶음·순서는 summary 맨 앞의 "API-ORD-번호"로 정해진다 (common/SwaggerOrderConfig).
 * ID는 모두 문자열. 체크박스 선택은 서버에 저장하지 않고 ORD-007·010·011 요청마다 ID로 받는다 (DB-35).
 */
@RestController
@RequestMapping("/api/v1")
public class CartController {

    static final String USER_HEADER_DESC = "로그인 사용자 ID(문자열). 실제로는 Gateway가 넣는다. "
            + "로컬 테스트에서는 비워 두면 기본 사용자(auth.default-user-id, 42)로 처리";

    private final CartService cartService;
    private final CurrentUser currentUser;

    public CartController(CartService cartService, CurrentUser currentUser) {
        this.cartService = cartService;
        this.currentUser = currentUser;
    }

    // ---------------------------------------------------------------- API-ORD-001
    @Operation(summary = "API-ORD-001 일반 상품 담기",
            description = "상품 1개를 장바구니 '담은 상품' 영역에 넣는다(PRODUCT entry). 이미 담긴 상품이면 수량을 더한다. 품절이면 담지 않는다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "담기 성공 (이미 있던 상품도 201)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "VALIDATION_ERROR / QUANTITY_ABOVE_MAX(합친 수량 99 초과)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "UNAUTHORIZED (X-User-Id 없음 + 기본 사용자 설정도 없음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "PRODUCT_NOT_FOUND",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "PRODUCT_SOLD_OUT",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE (상품 서비스 응답 없음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PostMapping("/cart/items")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<AddCartItemResponse> addItem(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Valid @RequestBody AddCartItemRequest request) {
        return ApiResponse.ok(cartService.addItem(currentUser.resolve(userId), request));
    }

    // ---------------------------------------------------------------- API-ORD-002
    @Operation(summary = "API-ORD-002 조합 단위 담기",
            description = "AI 조합(조합 서비스 API-CMB-I01), 피드(커뮤니티 API-COM-I01), 저장 조합(우리 saved_combination), "
                    + "구매 조합(PURCHASED_COMBINATION: 결제만 하고 저장하지 않은 조합의 결제한 구성, C-01)을 "
                    + "entry 하나로 담는다. 품절 상품도 함께 담는다. 같은 조합을 또 담으면 entry가 하나 더 생긴다. "
                    + "구매 조합은 장바구니에서 주문 다시 담기와 같이 sourceType REORDER로 보인다. "
                    + "테스트: cmb_9c10(AI, 품절 1), cmb_a3001(알레르기 경고), cmb_o7001(남의 조합), 피드 551, 저장 조합 sc_s2001(내 것)·sc_o7001(남의 것), "
                    + "구매 조합은 ORD-012 바로 구매 응답의 purchaseCombinationId")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "담기 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "VALIDATION_ERROR (sourceType 값 오류, sourceId 없음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "FORBIDDEN (남의 조합·저장 조합·구매 조합)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "SOURCE_NOT_FOUND (없는 조합·피드·구매 조합, 저장 해제된 조합)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "ALLERGY_CONFIRM_REQUIRED (AI 조합에 알레르기 경고. allergyWarningConfirmed=true로 다시 보내면 담김)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE (조합·커뮤니티·상품 서비스 응답 없음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PostMapping("/cart/combinations")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<CartDto.AddCombinationResponse> addCombination(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Valid @RequestBody CartDto.AddCombinationRequest request) {
        return ApiResponse.ok(cartService.addCombination(currentUser.resolve(userId), request));
    }

    // ---------------------------------------------------------------- API-ORD-003
    @Operation(summary = "API-ORD-003 주문 상품 다시 담기",
            description = "주문 내역의 장바구니 아이콘. 주문했던 상품을 같은 구성으로 다시 담는다(품절로 빠졌던 상품 포함). "
                    + "일반 상품은 일반 상품으로(이미 있으면 수량 합침), 조합은 REORDER entry로 담는다(sourceId = 구매 조합 ID). "
                    + "품절로 빠졌던 상품(checkout_exclusion)은 어느 조합 소속인지 저장되지 않아 일반 상품으로 담는다. "
                    + "테스트: 주문 ord_9001(사용자 42), ord_9002(사용자 7, 403), ord_9003(결제 안 됨, 404)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "다시 담기 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "FORBIDDEN (다른 사용자의 주문)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "ORDER_NOT_FOUND (없거나 결제 완료가 아닌 주문)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503", description = "SERVICE_UNAVAILABLE (상품 서비스 응답 없음)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PostMapping("/orders/{orderId}/reorder")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<CartDto.ReorderResponse> reorder(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Parameter(description = "주문 ID") @PathVariable String orderId) {
        return ApiResponse.ok(cartService.reorder(currentUser.resolve(userId), orderId));
    }

    // ---------------------------------------------------------------- API-ORD-004
    @Operation(summary = "API-ORD-004 장바구니 조회",
            description = "장바구니를 조합 영역(combinations)과 담은 상품 영역(items)으로 나눠 준다. 조합 행에는 detailRef(C-01 상세 보기용)가 있다. "
                    + "이름·가격·품절은 상품 서비스에서 받고, 상품 서비스가 응답하지 않으면 캐시 값으로 채운다. "
                    + "피드 조합 작성자 닉네임은 조회 때 커뮤니티에서 받는다(저장 안 함).")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "조회 성공 (빈 장바구니면 빈 배열, totalCount 0)")
    @GetMapping("/cart")
    public ApiResponse<CartView.Cart> getCart(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId) {
        return ApiResponse.ok(cartService.getCart(currentUser.resolve(userId)));
    }

    // ---------------------------------------------------------------- API-ORD-005
    @Operation(summary = "API-ORD-005 장바구니 개수 조회",
            description = "하단 탭·홈 배지 숫자. 일반 상품 행과 조합 묶음을 각각 1개로 센다(품절 포함, 수량·구성품은 안 더함). ORD-I01 currentCount와 같은 기준. 상품 서비스를 부르지 않는다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "조회 성공")
    @GetMapping("/cart/count")
    public ApiResponse<CartDto.CountResponse> count(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId) {
        return ApiResponse.ok(cartService.count(currentUser.resolve(userId)));
    }

    // ---------------------------------------------------------------- API-ORD-006
    @Operation(summary = "API-ORD-006 장바구니 상품 수량 변경",
            description = "일반 상품 줄과 조합 안 상품 줄 모두 이 API로 바꾼다. 조합 안 상품이면 cartCombinationId와 그 조합의 결제 금액(combinationAmount)도 준다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "변경 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "QUANTITY_BELOW_MIN (1 미만) / QUANTITY_ABOVE_MAX (99 초과) / VALIDATION_ERROR",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "FORBIDDEN (남의 줄)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "CART_ITEM_NOT_FOUND",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PatchMapping("/cart/items/{cartItemId}")
    public ApiResponse<CartDto.ChangeQuantityResponse> changeQuantity(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Parameter(description = "장바구니 상품 줄 ID (API-ORD-004 응답의 cartItemId)")
            @PathVariable String cartItemId,
            @Valid @RequestBody CartDto.ChangeQuantityRequest request) {
        return ApiResponse.ok(cartService.changeQuantity(currentUser.resolve(userId), cartItemId, request));
    }

    // ---------------------------------------------------------------- API-ORD-007
    @Operation(summary = "API-ORD-007 선택 대상 금액·수량 계산",
            description = "체크박스로 고른 일반 상품(cartItemIds)과 조합(cartCombinationIds)의 결제 금액·수량을 계산한다. "
                    + "조합 체크박스 하나가 안의 상품 전부의 선택을 정한다: 조합을 체크 해제하면(목록에서 빼면) 안의 상품이 모두 빠지고 장바구니에는 남는다. "
                    + "조합 안 상품은 따로 선택할 수 없다(FN-CART-002). 선택 취소는 삭제(ORD-008·009·010)와 다르다. "
                    + "선택은 서버에 저장하지 않으므로 체크가 바뀔 때마다 지금 목록을 보낸다. "
                    + "화면: 상단 \"선택 수/전체 수\" = selectedCount/totalCount, 하단 총 N개·금액 = payableQuantity·payableAmount(품절 제외). 아무것도 안 고르면 0.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "계산 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "VALIDATION_ERROR (장바구니에 없는 ID, 조합 안 상품을 cartItemIds로 보냄)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PostMapping("/cart/selection-summary")
    public ApiResponse<CartDto.SelectionSummaryResponse> selectionSummary(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Valid @RequestBody CartDto.SelectionRequest request) {
        return ApiResponse.ok(cartService.selectionSummary(currentUser.resolve(userId), request));
    }

    // ---------------------------------------------------------------- API-ORD-008
    @Operation(summary = "API-ORD-008 장바구니 상품 삭제",
            description = "상품 줄 하나를 지운다(일반 상품, 조합 안 상품 모두). 그 entry에 남은 줄이 없으면 entry도 지운다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "삭제 성공 (data는 null)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "FORBIDDEN (남의 줄)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "CART_ITEM_NOT_FOUND",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @DeleteMapping("/cart/items/{cartItemId}")
    public ApiResponse<Void> deleteItem(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Parameter(description = "장바구니 상품 줄 ID") @PathVariable String cartItemId) {
        cartService.deleteItem(currentUser.resolve(userId), cartItemId);
        return ApiResponse.ok();
    }

    // ---------------------------------------------------------------- API-ORD-009
    @Operation(summary = "API-ORD-009 장바구니 조합 삭제",
            description = "조합 묶음 하나를 안의 상품 줄과 함께 지운다(CASCADE가 없어 줄 → 묶음 순서로 지움). 같은 상품의 다른 조합·일반 상품은 그대로다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "삭제 성공 (data는 null)")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "FORBIDDEN (남의 조합)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "CART_COMBINATION_NOT_FOUND (없는 조합, 일반 상품 ID)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @DeleteMapping("/cart/combinations/{cartCombinationId}")
    public ApiResponse<Void> deleteEntry(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Parameter(description = "장바구니 조합 ID (API-ORD-004 응답의 cartCombinationId)")
            @PathVariable String cartCombinationId) {
        cartService.deleteEntry(currentUser.resolve(userId), cartCombinationId);
        return ApiResponse.ok();
    }

    // ---------------------------------------------------------------- API-ORD-010
    @Operation(summary = "API-ORD-010 장바구니 선택 삭제",
            description = "체크한 일반 상품(cartItemIds)과 조합(cartCombinationIds)을 한 번에 지운다. 둘 다 비면 400 EMPTY_SELECTION. "
                    + "없는 ID가 하나라도 있으면 아무것도 지우지 않는다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "삭제 성공")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "EMPTY_SELECTION (둘 다 비었음) / VALIDATION_ERROR (장바구니에 없는 ID)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PostMapping("/cart/batch-delete")
    public ApiResponse<CartDto.BatchDeleteResponse> batchDelete(
            @Parameter(description = USER_HEADER_DESC)
            @RequestHeader(value = CurrentUser.HEADER, required = false) String userId,
            @Valid @RequestBody CartDto.SelectionRequest request) {
        return ApiResponse.ok(cartService.batchDelete(currentUser.resolve(userId), request));
    }
}
