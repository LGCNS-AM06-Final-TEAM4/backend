package com.yorijori.catalog.controller;

import com.yorijori.catalog.dto.RecommendationSnapshotResponse;
import com.yorijori.catalog.service.RecommendationSnapshotService;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class RecommendationSnapshotController {
    private final RecommendationSnapshotService service;
    private final InternalAccess access;

    /** API-CAT-I05 추천용 불변 상품 스냅샷 조회. 두 번째 요청부터는 cursor만 받는다. */
    @GetMapping("/internal/v2/catalog/recommendation-snapshot")
    public ApiResponse<RecommendationSnapshotResponse> snapshot(HttpServletRequest http,
            @RequestParam(required = false) Integer size, @RequestParam(required = false) String knownVersion,
            @RequestParam(required = false) String knownManifestHash, @RequestParam(required = false) String cursor) {
        access.require(http);
        if (cursor == null) {
            return ApiResponse.ok(service.first(size == null ? 500 : size, knownVersion, knownManifestHash));
        }
        if (size != null || knownVersion != null || knownManifestHash != null) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        return ApiResponse.ok(service.next(cursor));
    }
}
