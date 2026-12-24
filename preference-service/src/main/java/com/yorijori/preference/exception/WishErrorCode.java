package com.yorijori.preference.exception;

import com.yorijori.common.exception.ErrorCode;

public enum WishErrorCode implements ErrorCode {
    EMPTY_SELECTION(400, "해제할 상품을 선택해 주세요."),
    TOO_MANY_TARGETS(400, "한 번에 100개까지 해제할 수 있습니다."),
    DUPLICATE_TARGET(400, "같은 상품을 중복 선택했습니다."),
    INVALID_SELECTION(400, "선택 항목을 확인해 주세요."),
    TOO_MANY_IDS(400, "상품은 최대 50개까지 조회할 수 있습니다."),
    WISH_CONFLICT(409, "찜 상태가 변경되었습니다. 다시 조회해 주세요."),
    PRODUCT_LOOKUP_UNAVAILABLE(503, "상품 정보를 확인할 수 없습니다.");

    private final int status;
    private final String message;

    WishErrorCode(int status, String message) {
        this.status = status;
        this.message = message;
    }

    public int status() { return status; }
    public String code() { return name(); }
    public String message() { return message; }
}
