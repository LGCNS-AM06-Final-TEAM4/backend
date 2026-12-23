package com.yorijori.order.client;

import com.yorijori.common.response.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

import java.util.List;

/**
 * 상품 서비스 내부 API. url이 비어 있으면 Eureka에서 catalog-service를 찾는다.
 * 내부 API라 X-Internal-Key 헤더에 INTERNAL_API_KEY 값을 넣어 보낸다 (없으면 catalog가 401).
 */
@FeignClient(name = "catalog-service", url = "${clients.catalog.url:}")
public interface CatalogApi {

    String INTERNAL_KEY_HEADER = "X-Internal-Key";

    record BatchRequest(List<String> productIds) {}

    record BatchResponse(List<ProductInfo> items, List<String> notFoundIds) {}

    /** API-CAT-I01 상품 일괄 조회 (한 번에 최대 200개). 응답은 공통 형식, data가 BatchResponse. */
    @PostMapping("/internal/v1/products/batch")
    ApiResponse<BatchResponse> findProducts(@RequestHeader(INTERNAL_KEY_HEADER) String internalKey,
                                            @RequestBody BatchRequest request);
}
