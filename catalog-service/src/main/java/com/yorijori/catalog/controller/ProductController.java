package com.yorijori.catalog.controller;

import com.yorijori.catalog.dto.ProductDetailResponse;
import com.yorijori.catalog.dto.ProductReviewsResponse;
import com.yorijori.catalog.service.ProductQueryService;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.security.ServiceRequestAuth;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class ProductController {

    private final ProductQueryService productQueryService;

    @GetMapping("/api/v1/products/{productId}")
    public ApiResponse<ProductDetailResponse> detail(HttpServletRequest request, @PathVariable String productId) {
        ServiceRequestAuth.member(request);
        return ApiResponse.ok(productQueryService.detail(productId));
    }

    @GetMapping("/api/v1/products/{productId}/reviews")
    public ApiResponse<ProductReviewsResponse> reviews(HttpServletRequest request, @PathVariable String productId,
            @RequestParam(defaultValue = "10") int size, @RequestParam(required = false) String cursor) {
        ServiceRequestAuth.member(request);
        return ApiResponse.ok(productQueryService.reviews(productId, size, cursor));
    }
}
