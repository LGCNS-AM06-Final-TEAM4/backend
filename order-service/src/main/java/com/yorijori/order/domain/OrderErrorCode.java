package com.yorijori.order.domain;

import com.yorijori.common.exception.ErrorCode;
import org.springframework.http.HttpStatus;

/** 오류 코드 (팀 API 명세서 v1.0). [제안] 표시는 팀 명세에 없는 코드. */
public enum OrderErrorCode implements ErrorCode {
    VALIDATION_ERROR(HttpStatus.BAD_REQUEST, "요청 값이 올바르지 않아요."),
    QUANTITY_BELOW_MIN(HttpStatus.BAD_REQUEST, "수량은 1개 이상이어야 해요."),
    EMPTY_SELECTION(HttpStatus.BAD_REQUEST, "선택한 항목이 없어요."),
    TOO_MANY_IDS(HttpStatus.BAD_REQUEST, "한 번에 100개까지 확인할 수 있어요."),
    QUANTITY_ABOVE_MAX(HttpStatus.BAD_REQUEST, "한 상품은 99개까지 담을 수 있어요."), // [제안]
    ENDPOINT_NOT_FOUND(HttpStatus.NOT_FOUND, "없는 주소예요."), // API 공통 코드 ENDPOINT_NOT_FOUND (주소 오타)
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "이 주소에서 쓸 수 없는 HTTP 메서드예요."), // [제안]
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "요청 본문은 JSON(Content-Type: application/json)으로 보내 주세요."), // [제안]
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "로그인이 필요해요."),
    FORBIDDEN(HttpStatus.FORBIDDEN, "접근할 수 없는 항목이에요."),
    PRODUCT_NOT_FOUND(HttpStatus.NOT_FOUND, "상품을 찾을 수 없어요."),
    CART_ITEM_NOT_FOUND(HttpStatus.NOT_FOUND, "장바구니에 없는 상품이에요."),
    CART_COMBINATION_NOT_FOUND(HttpStatus.NOT_FOUND, "장바구니에 없는 조합이에요."),
    SOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "조합을 찾을 수 없어요."),
    ORDER_NOT_FOUND(HttpStatus.NOT_FOUND, "주문을 찾을 수 없어요."),
    MY_COMBINATION_NOT_FOUND(HttpStatus.NOT_FOUND, "내 조합을 찾을 수 없어요."),
    NOT_PURCHASED(HttpStatus.CONFLICT, "결제하지 않은 조합이에요."),
    ALLERGY_CONFIRM_REQUIRED(HttpStatus.CONFLICT, "알레르기 주의 상품이 있어요. 그래도 담을까요?"),
    PRODUCT_SOLD_OUT(HttpStatus.CONFLICT, "품절된 상품이에요."),
    CART_CHANGED(HttpStatus.CONFLICT, "결제하는 동안 장바구니가 바뀌었어요. 다시 확인해 주세요."), // [제안] 결제 중 같은 묶음이 바뀜
    NOTHING_PAYABLE(HttpStatus.CONFLICT, "결제할 수 있는 상품이 없어요."),
    COMMAND_IN_PROGRESS(HttpStatus.CONFLICT, "결제를 처리하고 있어요."), // API 공통 규격 13번
    COMMAND_PAYLOAD_MISMATCH(HttpStatus.UNPROCESSABLE_CONTENT, "이미 다른 요청에 쓴 키예요."), // API 공통 규격 13번
    INSUFFICIENT_STOCK(HttpStatus.CONFLICT, "재고가 부족한 상품이 있어요."),
    PAYMENT_FAILED(HttpStatus.PAYMENT_REQUIRED, "결제에 실패했어요."), // [제안] 재고 검증 모드의 모의 결제 실패에만 쓴다
    PRODUCT_NOT_READY(HttpStatus.SERVICE_UNAVAILABLE, "상품 정보를 확인하지 못했어요. 잠시 후 다시 시도해 주세요."), // ORD-001
    CHECKOUT_NOT_READY(HttpStatus.SERVICE_UNAVAILABLE, "결제할 상품 정보를 확인하지 못했어요. 잠시 후 다시 시도해 주세요."), // ORD-011·012
    SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "잠시 후 다시 시도해 주세요."), // API 공통 코드 SERVICE_UNAVAILABLE (다른 서비스 응답 없음)
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했어요.");

    private final HttpStatus status;
    private final String message;

    OrderErrorCode(HttpStatus status, String message) {
        this.status = status;
        this.message = message;
    }

    @Override
    public int status() {
        return status.value();
    }

    /** 응답의 code. enum 이름을 그대로 쓴다 (팀 API 명세서). */
    @Override
    public String code() {
        return name();
    }

    @Override
    public String message() {
        return message;
    }
}
