package com.yorijori.catalog.controller;

import com.yorijori.catalog.dto.AutocompleteResponse;
import com.yorijori.catalog.dto.CandidateResponse;
import com.yorijori.catalog.dto.PopularSearchResponse;
import com.yorijori.catalog.dto.RecentKeywordsResponse;
import com.yorijori.catalog.dto.SearchResponse;
import com.yorijori.catalog.dto.SearchSelectionRequest;
import com.yorijori.catalog.service.PopularSearchService;
import com.yorijori.catalog.service.ProductCandidateService;
import com.yorijori.catalog.service.ProductSearchService;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import com.yorijori.common.security.ServiceRequestAuth;
import jakarta.validation.Valid;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class ProductSearchController {
    private final ProductSearchService search;
    private final ProductCandidateService candidates;
    private final PopularSearchService popular;
    private final ServiceRequestAuth auth;

    @GetMapping("/api/v1/products/search/recent-keywords")
    public ResponseEntity<ApiResponse<RecentKeywordsResponse>> recentKeywords(HttpServletRequest request) {
        var history = search.recentKeywords(ServiceRequestAuth.member(request));
        return ResponseEntity.ok().eTag(history.etag()).cacheControl(CacheControl.noStore().cachePrivate())
                .body(ApiResponse.ok(history.body()));
    }

    @DeleteMapping("/api/v1/products/search/recent-keywords")
    public ResponseEntity<ApiResponse<Void>> deleteKeyword(HttpServletRequest request, @RequestParam(required = false) String keyword,
            @RequestHeader(value = "If-Match", required = false) String version,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        search.deleteKeyword(ServiceRequestAuth.member(request), keyword, version, requestId(key));
        return response(null);
    }

    @GetMapping("/api/v1/products/search")
    public ResponseEntity<ApiResponse<SearchResponse>> search(HttpServletRequest request, @RequestParam String keyword,
            @RequestParam(defaultValue = "POPULAR") ProductSearchService.Sort sort,
            @RequestParam(defaultValue = "20") int size, @RequestParam(required = false) String cursor,
            @RequestHeader(value = "Search-Request-Id", required = false) String requestId,
            @RequestHeader(value = "Recent-Search-Version", required = false) String recentVersion) {
        return response(search.search(ServiceRequestAuth.member(request), keyword, sort, size, cursor, requestId(requestId), recentVersion));
    }

    @GetMapping("/api/v1/products/search/autocomplete")
    public ResponseEntity<ApiResponse<AutocompleteResponse>> autocomplete(HttpServletRequest request, @RequestParam String keyword,
            @RequestHeader(value = "Search-Request-Id", required = false) String requestId) {
        return response(search.autocomplete(ServiceRequestAuth.member(request), keyword, requestId(requestId)));
    }

    @GetMapping("/api/v1/products/search/popular")
    public ResponseEntity<ApiResponse<PopularSearchResponse>> popular(HttpServletRequest request) {
        return response(popular.popular(ServiceRequestAuth.member(request)));
    }

    @PostMapping("/api/v1/products/search/selections")
    public ResponseEntity<ApiResponse<Void>> select(HttpServletRequest request, @Valid @RequestBody SearchSelectionRequest body) {
        popular.select(ServiceRequestAuth.member(request), body);
        return response(null);
    }

    @GetMapping("/internal/v1/products/candidates")
    public ResponseEntity<ApiResponse<CandidateResponse>> candidates(HttpServletRequest request,
            @RequestParam(required = false) String keyword, @RequestParam(required = false) String ingredient,
            @RequestParam(required = false) String categoryId, @RequestParam(defaultValue = "true") boolean excludeSoldOut,
            @RequestParam(defaultValue = "POPULAR") ProductSearchService.Sort sort, @RequestParam(defaultValue = "20") int size) {
        auth.requireInternal(request);
        return response(candidates.candidates(keyword, ingredient, categoryId, excludeSoldOut, sort, size));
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
