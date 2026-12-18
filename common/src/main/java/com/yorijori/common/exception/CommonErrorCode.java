package com.yorijori.common.exception;

public enum CommonErrorCode implements ErrorCode {

    INVALID_INPUT(400, "COMMON_400", "잘못된 요청입니다."),
    UNAUTHORIZED(401, "COMMON_401", "인증이 필요합니다."),
    FORBIDDEN(403, "COMMON_403", "접근 권한이 없습니다."),
    NOT_FOUND(404, "COMMON_404", "요청한 리소스를 찾을 수 없습니다."),
    CONFLICT(409, "COMMON_409", "리소스 상태가 충돌했습니다."),
    INTERNAL_SERVER_ERROR(500, "COMMON_500", "서버 내부 오류가 발생했습니다.");

    private final int status;
    private final String code;
    private final String message;

    CommonErrorCode(int status, String code, String message) {
        this.status = status;
        this.code = code;
        this.message = message;
    }

    @Override
    public int status() {
        return status;
    }

    @Override
    public String code() {
        return code;
    }

    @Override
    public String message() {
        return message;
    }
}
