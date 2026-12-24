package com.yorijori.catalog.exception;

import com.yorijori.catalog.controller.ProductSearchController;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.exception.CommonErrorCode;
import org.springframework.web.method.HandlerMethod;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = ProductSearchController.class)
public class SearchDataExceptionHandler {
    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ApiResponse<Void>> unavailable(Exception ignored, HandlerMethod handler) {
        var error = "search".equals(handler.getMethod().getName())
                ? SearchErrorCode.SEARCH_HISTORY_NOT_READY : CommonErrorCode.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(503).header("Cache-Control", "private, no-store")
                .body(ApiResponse.error(error));
    }
}
