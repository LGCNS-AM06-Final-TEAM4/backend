package com.yorijori.catalog.controller;

import com.yorijori.catalog.dto.ProductBatchResponse;
import com.yorijori.catalog.dto.ProductCopyResponse;
import com.yorijori.catalog.dto.ProductDisplayResponse;
import com.yorijori.catalog.exception.CatalogOperationError;
import com.yorijori.catalog.repository.ProductBatchRepository;
import com.yorijori.catalog.repository.ProductDisplayRepository;
import com.yorijori.catalog.service.ProductCopyService;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashSet;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequiredArgsConstructor
public class ProductBatchController {
    private final ProductBatchRepository repository;
    private final ProductCopyService copies;
    private final ProductDisplayRepository displays;
    private final InternalAccess access;

    public record Request(List<JsonNode> productIds) {}

    @PostMapping("/internal/v1/products/batch")
    public ApiResponse<ProductBatchResponse> batch(HttpServletRequest http, @RequestBody Request request) {
        access.require(http);
        return ApiResponse.ok(repository.find(uniqueIds(request)));
    }

    /** API-CAT-I03 일반 상품 사본 전체·증분 순회 */
    @GetMapping("/internal/v1/products")
    public ApiResponse<ProductCopyResponse> copy(HttpServletRequest http,
            @RequestParam(required = false) String updatedSince, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "500") int size) {
        access.require(http);
        return ApiResponse.ok(copies.page(updatedSince, cursor, size));
    }

    /** API-CAT-I06 홈 상품 표시 일괄 조회. 일부 상품만 표시할 수 없으면 200, 조회 자체가 실패하면 503이다. */
    @PostMapping("/internal/v1/products/display-batch")
    public ApiResponse<ProductDisplayResponse> display(HttpServletRequest http, @RequestBody Request request) {
        access.require(http);
        var ids = uniqueIds(request);
        try {
            return ApiResponse.ok(displays.find(ids));
        } catch (DataAccessException e) {
            throw new BusinessException(CatalogOperationError.DISPLAY_NOT_READY, null, e);
        }
    }

    private static List<String> uniqueIds(Request request) {
        var ids = request.productIds();
        if (ids == null || ids.isEmpty()) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        if (ids.size() > 200) {
            throw new BusinessException(CatalogOperationError.TOO_MANY_IDS);
        }
        var unique = new LinkedHashSet<String>();
        for (var id : ids) {
            unique.add(InternalInput.id(id));
        }
        return List.copyOf(unique);
    }
}
