package com.yorijori.catalog.exception;

import com.yorijori.common.exception.ErrorCode;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public enum RecommendationErrorCode implements ErrorCode {
    SNAPSHOT_REVOKED(409, "추천용 상품 데이터가 철회됐습니다. 받은 데이터를 쓰지 말고 처음부터 다시 받아 주세요."),
    SNAPSHOT_CURSOR_EXPIRED(409, "커서가 만료됐습니다. 처음부터 다시 받아 주세요."),
    SNAPSHOT_NOT_READY(503, "제공할 수 있는 추천용 상품 데이터가 없습니다.");

    private final int status;
    private final String message;

    public int status() { return status; }
    public String code() { return name(); }
    public String message() { return message; }
}
