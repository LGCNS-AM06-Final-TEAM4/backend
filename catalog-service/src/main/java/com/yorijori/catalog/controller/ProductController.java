package com.yorijori.catalog.controller;

import com.yorijori.catalog.dto.ProductDetailResponse;
import com.yorijori.catalog.service.ProductQueryService;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import java.security.Principal;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class ProductController {

    private final ProductQueryService productQueryService;

    @GetMapping("/api/v1/products/{productId}")
    public ApiResponse<ProductDetailResponse> detail(Principal principal, @PathVariable String productId) {
        // 인증 연동 전에는 클라이언트가 보낸 X-User-Id를 회원 인증 근거로 사용하지 않는다.
        String userId = principal == null ? null : principal.getName();
        if (userId == null || userId.isBlank() || userId.length() > 64) {
            throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        }
        return ApiResponse.ok(productQueryService.detail(productId));
    }
}
