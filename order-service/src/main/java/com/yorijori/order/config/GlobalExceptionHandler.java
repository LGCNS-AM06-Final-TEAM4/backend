package com.yorijori.order.config;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.ErrorCode;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.dto.ErrorResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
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

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadable(HttpMessageNotReadableException e) {
        return build(OrderErrorCode.VALIDATION_ERROR, "요청 본문(JSON)을 읽을 수 없어요.");
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ErrorResponse> handleMissingHeader(MissingRequestHeaderException e) {
        return build(OrderErrorCode.VALIDATION_ERROR, e.getHeaderName() + " 헤더가 필요해요.");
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

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleOthers(Exception e) {
        log.error("처리하지 못한 오류", e);
        return build(OrderErrorCode.INTERNAL_ERROR, OrderErrorCode.INTERNAL_ERROR.message());
    }

    private ResponseEntity<ErrorResponse> build(ErrorCode code, String message) {
        return ResponseEntity.status(code.status()).body(ErrorResponse.of(code, message));
    }
}
