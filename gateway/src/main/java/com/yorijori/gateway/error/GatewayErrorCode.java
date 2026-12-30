package com.yorijori.gateway.error;

import com.yorijori.common.exception.ErrorCode;

/** gateway만 쓰는 오류 코드. 여러 서비스가 함께 쓰는 코드는 common의 CommonErrorCode에 있다. */
enum GatewayErrorCode implements ErrorCode {

    // TODO(team): 코드 이름과 문구 확인
    PAYLOAD_TOO_LARGE(413, "보낸 내용이 너무 큽니다.");

    private final int status;
    private final String message;

    GatewayErrorCode(int status, String message) {
        this.status = status;
        this.message = message;
    }

    @Override
    public int status() {
        return status;
    }

    @Override
    public String code() {
        return name();
    }

    @Override
    public String message() {
        return message;
    }
}
