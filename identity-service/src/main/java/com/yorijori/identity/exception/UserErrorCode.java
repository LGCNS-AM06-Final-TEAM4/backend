package com.yorijori.identity.exception;

import com.yorijori.common.exception.ErrorCode;
import lombok.RequiredArgsConstructor;

// API 명세서 API-ID-I01의 에러 코드
@RequiredArgsConstructor
public enum UserErrorCode implements ErrorCode {

    TOO_MANY_IDS(400, "한 번에 조회할 수 있는 사용자 수를 넘었습니다.");

    private final int status;
    private final String message;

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
