package com.yorijori.common.exception;

import com.yorijori.common.response.ApiResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 모든 서비스의 예외를 공통 응답 형식으로 바꾼다. CommonExceptionHandlerAutoConfiguration이 자동으로 등록한다.
 *
 * <p>서비스에 @RestControllerAdvice가 있으면 그쪽이 먼저 처리하고, 거기서 다루지 않는 예외만 여기로 온다.
 */
@RestControllerAdvice
public class CommonExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(CommonExceptionHandler.class);

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<ApiResponse<Void>> handleBusiness(BusinessException e) {
        if (e.getErrorCode().status() >= 500) {
            log.error("서버 오류", e);
        }
        return ResponseEntity.status(e.getErrorCode().status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(e.getErrorCode(), e.getMessage()));
    }

    // 깨진 JSON, 경로·쿼리 값의 타입 오류. 필수 값 누락과 @Valid 실패는 아래 400에서 처리한다
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiResponse<Void>> handleInvalidInput() {
        return error(CommonErrorCode.VALIDATION_ERROR, HttpHeaders.EMPTY);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ApiResponse<Void>> handleEndpointNotFound() {
        return error(CommonErrorCode.ENDPOINT_NOT_FOUND, HttpHeaders.EMPTY);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiResponse<Void>> handleOthers(Exception e) throws Exception {
        if (e instanceof org.springframework.web.ErrorResponse response) {
            CommonErrorCode errorCode = switch (response.getStatusCode().value()) {
                case 400 -> CommonErrorCode.VALIDATION_ERROR;
                case 401 -> CommonErrorCode.UNAUTHORIZED;
                case 403 -> CommonErrorCode.FORBIDDEN;
                case 405 -> CommonErrorCode.METHOD_NOT_ALLOWED;
                case 415 -> CommonErrorCode.UNSUPPORTED_MEDIA_TYPE;
                case 428 -> CommonErrorCode.PRECONDITION_REQUIRED;
                case 503 -> CommonErrorCode.SERVICE_UNAVAILABLE;
                case 500 -> CommonErrorCode.INTERNAL_ERROR;
                // 공통 코드가 없는 상태는 Spring 기본 응답을 그대로 둔다
                default -> throw e;
            };
            if (errorCode.status() >= 500) {
                log.error("처리하지 못한 예외", e);
            }
            // 405의 Allow처럼 Spring이 정한 헤더를 유지한다
            return error(errorCode, response.getHeaders());
        }
        if (isHandledBySpring(e)) {
            throw e;
        }
        log.error("처리하지 못한 예외", e);
        return error(CommonErrorCode.INTERNAL_ERROR, HttpHeaders.EMPTY);
    }

    // @ResponseStatus가 붙은 예외는 선언한 상태로, 보안 예외는 Spring Security 필터가 401·403으로 바꾼다.
    // Security를 쓰지 않는 서비스도 있어 클래스 대신 패키지 이름으로 확인한다
    private static boolean isHandledBySpring(Exception e) {
        return AnnotatedElementUtils.hasAnnotation(e.getClass(), ResponseStatus.class)
                || e.getClass().getPackageName().startsWith("org.springframework.security.");
    }

    // 클라이언트가 JSON을 받지 않겠다고 해도(Accept) 에러는 JSON으로 보낸다
    private static ResponseEntity<ApiResponse<Void>> error(ErrorCode errorCode, HttpHeaders headers) {
        return ResponseEntity.status(errorCode.status()).headers(headers)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(errorCode));
    }
}
