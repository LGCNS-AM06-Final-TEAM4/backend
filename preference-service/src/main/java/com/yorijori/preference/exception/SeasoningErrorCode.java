package com.yorijori.preference.exception;

import com.yorijori.common.exception.ErrorCode;

public enum SeasoningErrorCode implements ErrorCode {
    INVALID_SEASONING(400, "조미료 입력을 확인해 주세요."),
    DUPLICATE_SEASONING(409, "이미 담긴 조미료예요.");

    private final int status;
    private final String message;

    SeasoningErrorCode(int status, String message) {
        this.status = status;
        this.message = message;
    }

    public int status() { return status; }
    public String code() { return name(); }
    public String message() { return message; }
}
