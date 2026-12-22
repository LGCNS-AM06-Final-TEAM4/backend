package com.yorijori.community.exception;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.exception.ErrorCode;
import com.yorijori.common.response.ApiResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

// 모든 실패를 공통 응답 형식으로 내려준다. 공통 예외 핸들러가 common에 생기면 이 클래스는 지운다.
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<ApiResponse<Void>> handleBusiness(BusinessException e) {
        return ResponseEntity.status(e.getErrorCode().status())
                .body(ApiResponse.error(e.getErrorCode(), e.getMessage()));
    }

    // 본문 JSON 오류, 경로·쿼리 값의 타입 오류. 서버 쪽 변환 오류(변환기 없음)는 500으로 남긴다
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiResponse<Void>> handleInvalidInput() {
        return error(CommonErrorCode.INVALID_INPUT);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ApiResponse<Void>> handleNotFound() {
        return error(CommonErrorCode.NOT_FOUND);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception e) throws Exception {
        if (e instanceof ErrorResponse response) {
            // 필수 값 누락, @Valid 실패 등 Spring이 400으로 정한 예외
            if (response.getStatusCode().isSameCodeAs(HttpStatus.BAD_REQUEST)) {
                return error(CommonErrorCode.INVALID_INPUT);
            }
            // 405·415 등은 공통 코드가 없어 Spring 기본 응답을 그대로 둔다
            throw e;
        }
        log.error("처리하지 못한 예외", e);
        return error(CommonErrorCode.INTERNAL_SERVER_ERROR);
    }

    private ResponseEntity<ApiResponse<Void>> error(ErrorCode errorCode) {
        return ResponseEntity.status(errorCode.status()).body(ApiResponse.error(errorCode));
    }
}
