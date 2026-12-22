package com.yorijori.catalog.controller;

import com.yorijori.catalog.dto.AutocompleteResponse;
import com.yorijori.catalog.dto.CandidateResponse;
import com.yorijori.catalog.dto.SearchResponse;
import com.yorijori.catalog.service.ProductCandidateService;
import com.yorijori.catalog.service.ProductSearchService;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.security.Principal;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class ProductSearchController {
    private final ProductSearchService search;
    private final ProductCandidateService candidates;

    @GetMapping("/api/v1/products/search")
    public ResponseEntity<ApiResponse<SearchResponse>> search(Principal principal, @RequestParam String keyword,
            @RequestParam(defaultValue = "POPULAR") ProductSearchService.Sort sort,
            @RequestParam(defaultValue = "20") int size, @RequestParam(required = false) String cursor,
            @RequestHeader(value = "Search-Request-Id", required = false) String requestId,
            @RequestHeader(value = "Recent-Search-Version", required = false) String recentVersion) {
        return response(search.search(user(principal), keyword, sort, size, cursor, requestId(requestId), recentVersion));
    }

    @GetMapping("/api/v1/products/search/autocomplete")
    public ResponseEntity<ApiResponse<AutocompleteResponse>> autocomplete(Principal principal, @RequestParam String keyword,
            @RequestHeader(value = "Search-Request-Id", required = false) String requestId) {
        return response(search.autocomplete(user(principal), keyword, requestId(requestId)));
    }

    @GetMapping("/internal/v1/products/candidates")
    public ResponseEntity<ApiResponse<CandidateResponse>> candidates(HttpServletRequest request,
            @RequestParam(required = false) String keyword, @RequestParam(required = false) String ingredient,
            @RequestParam(required = false) String categoryId, @RequestParam(defaultValue = "true") boolean excludeSoldOut,
            @RequestParam(defaultValue = "POPULAR") ProductSearchService.Sort sort, @RequestParam(defaultValue = "20") int size) {
        if (!request.isUserInRole("COMBINATION_SERVICE")) { throw new BusinessException(CommonErrorCode.FORBIDDEN); }
        return response(candidates.candidates(keyword, ingredient, categoryId, excludeSoldOut, sort, size));
    }

    private static String user(Principal principal) {
        String user = principal == null ? null : principal.getName();
        if (user == null || user.isBlank() || user.length() > 64) { throw new BusinessException(CommonErrorCode.UNAUTHORIZED); }
        return user;
    }

    private static UUID requestId(String value) {
        if (value == null) { return null; }
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equalsIgnoreCase(value) || id.variant() != 2) { throw new IllegalArgumentException(); }
            return id;
        } catch (IllegalArgumentException e) { throw new BusinessException(CommonErrorCode.VALIDATION_ERROR); }
    }

    private static <T> ResponseEntity<ApiResponse<T>> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate()).body(ApiResponse.ok(body));
    }
}
