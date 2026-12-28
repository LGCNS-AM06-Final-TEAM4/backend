package com.yorijori.catalog.exception;

import com.yorijori.common.exception.ErrorCode;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public enum CatalogOperationError implements ErrorCode {
    TOO_MANY_IDS(400, "상품은 최대 200개까지 조회할 수 있습니다."),
    SKU_NOT_FOUND(404, "상품 옵션을 찾을 수 없습니다."),
    INVALID_RESERVATION_STATE(409, "예약 상태 또는 예약 내역이 일치하지 않습니다."),
    INVENTORY_NOT_READY(503, "가용 재고가 확인되지 않았습니다."),
    DISPLAY_NOT_READY(503, "상품 표시 정보를 조회하지 못했습니다.");

    private final int status;
    private final String message;

    public int status() { return status; }
    public String code() { return name(); }
    public String message() { return message; }
}
