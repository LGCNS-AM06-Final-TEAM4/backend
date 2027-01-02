package com.yorijori.preference.exception;

import com.yorijori.common.exception.ErrorCode;

public enum HouseholdSizeErrorCode implements ErrorCode {
    ONBOARDING_INCOMPLETE(409, "온보딩을 완료한 뒤 기본 인원을 바꿀 수 있습니다.");

    private final int status;
    private final String message;

    HouseholdSizeErrorCode(int status, String message) {
        this.status = status;
        this.message = message;
    }

    public int status() { return status; }
    public String code() { return name(); }
    public String message() { return message; }
}
