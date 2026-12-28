package com.yorijori.identity.exception;

import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.exception.ErrorCode;
import com.yorijori.common.response.ApiResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

/** multipart 해석은 컨트롤러를 부르기 전에 실패하므로 여기서 에러 코드로 바꿉니다. */
@RestControllerAdvice
public class UploadExceptionHandler {

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ApiResponse<Void>> handleTooLarge() {
        return error(UserErrorCode.IMAGE_TOO_LARGE);
    }

    @ExceptionHandler(MultipartException.class)
    ResponseEntity<ApiResponse<Void>> handleBrokenMultipart() {
        return error(CommonErrorCode.VALIDATION_ERROR);
    }

    private static ResponseEntity<ApiResponse<Void>> error(ErrorCode errorCode) {
        return ResponseEntity.status(errorCode.status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(errorCode));
    }
}
