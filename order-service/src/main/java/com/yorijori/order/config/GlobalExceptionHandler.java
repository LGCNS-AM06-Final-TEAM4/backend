package com.yorijori.order.config;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.ErrorCode;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.dto.ErrorResponse;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ErrorResponse> handleApi(BusinessException e) {
        return build(e.getErrorCode(), e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException e) {
        var field = e.getBindingResult().getFieldError();
        String message = field == null ? OrderErrorCode.VALIDATION_ERROR.message()
                : field.getField() + ": " + field.getDefaultMessage();
        return build(OrderErrorCode.VALIDATION_ERROR, message);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ErrorResponse> handleMethodValidation(HandlerMethodValidationException e) {
        return build(OrderErrorCode.VALIDATION_ERROR, OrderErrorCode.VALIDATION_ERROR.message());
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ErrorResponse> handleConstraintViolation(ConstraintViolationException e) {
        String message = e.getConstraintViolations().stream()
                .findFirst()
                .map(v -> v.getPropertyPath() + ": " + v.getMessage())
                .orElse(OrderErrorCode.VALIDATION_ERROR.message());
        return build(OrderErrorCode.VALIDATION_ERROR, message);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadable(HttpMessageNotReadableException e) {
        return build(OrderErrorCode.VALIDATION_ERROR, "요청 본문(JSON)을 읽을 수 없어요.");
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ErrorResponse> handleMissingHeader(MissingRequestHeaderException e) {
        return build(OrderErrorCode.VALIDATION_ERROR, e.getHeaderName() + " 헤더가 필요해요.");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorResponse> handleMissingParam(MissingServletRequestParameterException e) {
        return build(OrderErrorCode.VALIDATION_ERROR, e.getParameterName() + " 파라미터가 필요해요.");
    }

    /** 경로 변수 형식 오류. 예: DELETE /api/v1/cart/items/abc */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        return build(OrderErrorCode.VALIDATION_ERROR, e.getName() + ": 형식이 올바르지 않아요.");
    }

    /** 본문을 JSON이 아닌 형식으로 보냄. 예: Postman Body가 raw → Text (Content-Type: text/plain) */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleMediaType(HttpMediaTypeNotSupportedException e) {
        String sent = e.getContentType() == null ? "없음" : e.getContentType().toString();
        return build(OrderErrorCode.UNSUPPORTED_MEDIA_TYPE, OrderErrorCode.UNSUPPORTED_MEDIA_TYPE.message() + " (보낸 Content-Type: " + sent + ")");
    }

    /** 주소는 맞는데 메서드가 틀림. 예: 수량 변경(PATCH)을 POST로 보냄 */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleMethod(HttpRequestMethodNotSupportedException e) {
        String allowed = e.getSupportedHttpMethods() == null ? "" : " 쓸 수 있는 메서드: " + e.getSupportedHttpMethods();
        return build(OrderErrorCode.METHOD_NOT_ALLOWED, e.getMethod() + "는 " + OrderErrorCode.METHOD_NOT_ALLOWED.message() + allowed);
    }

    /** 없는 주소. 예: /api/v1/cart/item (s 빠짐) */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResponse> handleNoResource(NoResourceFoundException e) {
        return build(OrderErrorCode.NOT_FOUND, OrderErrorCode.NOT_FOUND.message() + " (/" + e.getResourcePath() + ")");
    }

    /** ResponseStatusException 등 표준 Spring MVC 오류의 HTTP 상태 코드를 500으로 덮지 않고 보존한다. */
    @ExceptionHandler(ErrorResponseException.class)
    public ResponseEntity<ErrorResponse> handleSpringErrorResponse(ErrorResponseException e) {
        int status = e.getStatusCode().value();
        String code = switch (status) {
            case 400 -> OrderErrorCode.VALIDATION_ERROR.code();
            case 401 -> OrderErrorCode.UNAUTHORIZED.code();
            case 403 -> OrderErrorCode.FORBIDDEN.code();
            case 404 -> OrderErrorCode.NOT_FOUND.code();
            case 405 -> OrderErrorCode.METHOD_NOT_ALLOWED.code();
            case 415 -> OrderErrorCode.UNSUPPORTED_MEDIA_TYPE.code();
            default -> status >= 500 ? OrderErrorCode.INTERNAL_ERROR.code() : OrderErrorCode.VALIDATION_ERROR.code();
        };
        String message = e.getBody().getDetail();
        if (message == null || message.isBlank()) {
            message = status >= 500 ? OrderErrorCode.INTERNAL_ERROR.message() : OrderErrorCode.VALIDATION_ERROR.message();
        }
        return ResponseEntity.status(status).body(ErrorResponse.of(status, code, message));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleOthers(Exception e) {
        log.error("처리하지 못한 오류", e);
        return build(OrderErrorCode.INTERNAL_ERROR, OrderErrorCode.INTERNAL_ERROR.message());
    }

    private ResponseEntity<ErrorResponse> build(ErrorCode code, String message) {
        return ResponseEntity.status(code.status()).body(ErrorResponse.of(code, message));
    }
}
