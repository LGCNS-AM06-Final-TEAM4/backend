package com.yorijori.preference.exception;

import com.yorijori.common.exception.ErrorCode;

public enum ResetErrorCode implements ErrorCode {
    ACCOUNT_BLOCKED(403, "탈퇴 처리된 계정입니다."),
    SAVE_FAILED(503, "취향을 초기화하지 못했습니다.");

    private final int status;
    private final String message;

    ResetErrorCode(int status, String message) {
        this.status = status;
        this.message = message;
    }

    public int status() { return status; }
    public String code() { return name(); }
    public String message() { return message; }
}
