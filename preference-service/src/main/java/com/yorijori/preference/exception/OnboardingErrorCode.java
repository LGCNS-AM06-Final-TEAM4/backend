package com.yorijori.preference.exception;

import com.yorijori.common.exception.ErrorCode;

public enum OnboardingErrorCode implements ErrorCode {
    NO_CHANGES(400, "변경된 항목이 없습니다."),
    SAFETY_CONTEXT_NOT_READY(503, "알레르기 정보를 확인할 수 없습니다."),
    ALREADY_ONBOARDED(409, "이미 온보딩을 완료했습니다."),
    USER_NOT_FOUND(404, "사용자를 찾을 수 없습니다."),
    PROFILE_READ_UNAVAILABLE(503, "온보딩 완료 여부를 확인할 수 없습니다."),
    SAVE_FAILED(500, "저장하지 못했어요. 다시 시도해 주세요"),
    SAVE_RESULT_UNKNOWN(503, "저장 결과를 확인할 수 없습니다. 같은 키로 재시도해 주세요.");

    private final int status;
    private final String message;

    OnboardingErrorCode(int status, String message) {
        this.status = status;
        this.message = message;
    }

    public int status() { return status; }
    public String code() { return name(); }
    public String message() { return message; }
}
