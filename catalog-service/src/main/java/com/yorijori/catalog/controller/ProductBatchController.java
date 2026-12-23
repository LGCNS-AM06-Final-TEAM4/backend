package com.yorijori.catalog.controller;

import com.yorijori.catalog.dto.ProductBatchResponse;
import com.yorijori.catalog.exception.CatalogOperationError;
import com.yorijori.catalog.repository.ProductBatchRepository;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashSet;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequiredArgsConstructor
public class ProductBatchController {
    private final ProductBatchRepository repository;

    public record Request(List<JsonNode> productIds) {}

    @PostMapping("/internal/v1/products/batch")
    public ApiResponse<ProductBatchResponse> batch(HttpServletRequest http, @RequestBody Request request) {
        InternalAccess.require(http, "ORDER_SERVICE", "COMBINATION_SERVICE", "COMMUNITY_SERVICE");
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
        return ApiResponse.ok(repository.find(List.copyOf(unique)));
    }
}
