package com.yorijori.common.response;

import com.yorijori.common.exception.ErrorCode;
import com.yorijori.common.exception.ErrorResponse;
import java.util.Objects;

public record ApiResponse<T>(
        boolean success,
        T data,
        ErrorResponse error
) {

    public static ApiResponse<Void> ok() {
        return new ApiResponse<>(true, null, null);
    }

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(true, data, null);
    }

    public static ApiResponse<Void> error(ErrorCode errorCode) {
        return new ApiResponse<>(false, null, ErrorResponse.of(errorCode));
    }

    public static ApiResponse<Void> error(ErrorCode errorCode, String message) {
        return new ApiResponse<>(false, null, ErrorResponse.of(errorCode, message));
    }

    public static ApiResponse<Void> error(ErrorResponse error) {
        Objects.requireNonNull(error, "error must not be null");
        return new ApiResponse<>(false, null, error);
    }
}
