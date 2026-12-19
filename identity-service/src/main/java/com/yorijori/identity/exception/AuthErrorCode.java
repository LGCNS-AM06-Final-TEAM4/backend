package com.yorijori.identity.exception;

import com.yorijori.common.exception.ErrorCode;
import lombok.RequiredArgsConstructor;

// API 명세서 API-ID-001의 에러 코드
@RequiredArgsConstructor
public enum AuthErrorCode implements ErrorCode {

    UNSUPPORTED_PROVIDER(400, "지원하지 않는 로그인 방식이에요"),
    OAUTH_FAILED(401, "로그인에 실패했어요");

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
