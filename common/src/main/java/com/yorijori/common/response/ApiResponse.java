package com.yorijori.common.response;

import com.yorijori.common.exception.ErrorCode;
import com.yorijori.common.exception.ErrorResponse;
import java.time.Instant;
import java.util.Objects;

public record ApiResponse<T>(
        boolean success,
        T data,
        ErrorResponse error,
        Instant timestamp
) {

    public static ApiResponse<Void> ok() {
        return new ApiResponse<>(true, null, null, Instant.now());
    }

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(true, data, null, Instant.now());
    }

    public static ApiResponse<Void> error(ErrorCode errorCode) {
        return new ApiResponse<>(false, null, ErrorResponse.of(errorCode), Instant.now());
    }

    public static ApiResponse<Void> error(ErrorCode errorCode, String message) {
        return new ApiResponse<>(false, null, ErrorResponse.of(errorCode, message), Instant.now());
    }

    public static ApiResponse<Void> error(ErrorResponse error) {
        Objects.requireNonNull(error, "error must not be null");
        return new ApiResponse<>(false, null, error, Instant.now());
    }
}
