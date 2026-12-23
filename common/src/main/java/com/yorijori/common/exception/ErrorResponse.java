package com.yorijori.common.exception;

import java.util.Objects;

public record ErrorResponse(String code, String message) {

    public static ErrorResponse of(ErrorCode errorCode) {
        Objects.requireNonNull(errorCode, "errorCode must not be null");
        return new ErrorResponse(errorCode.code(), errorCode.message());
    }

    public static ErrorResponse of(ErrorCode errorCode, String message) {
        Objects.requireNonNull(errorCode, "errorCode must not be null");
        String resolved = (message == null || message.isBlank()) ? errorCode.message() : message;
        return new ErrorResponse(errorCode.code(), resolved);
    }
}
