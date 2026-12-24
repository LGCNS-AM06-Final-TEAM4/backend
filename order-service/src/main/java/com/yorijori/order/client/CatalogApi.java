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

    record InventoryItem(String skuId, int quantity) {}

    /** operationType: RESERVE | COMMIT | RELEASE. items는 정확히 1건 (catalog 제약). */
    record InventoryRequest(String commandId, String orderId, String operationType, List<InventoryItem> items) {}

    /** status: RESERVED | COMMITTED | RELEASED | INSUFFICIENT | SOLD_OUT. inventoryVersion은 10진 문자열. */
    record InventoryResult(String skuId, String status, Integer availableQuantity, String inventoryVersion) {}

    record InventoryResponse(String orderId, String operationType, List<InventoryResult> results) {}

    /**
     * API-CAT-I04 재고 예약·확정·해제 [백엔드 검증 전용]. catalog가 inventory-test 프로필일 때만 열린다.
     * order도 inventory-test 프로필에서만 부른다 (InventoryClient). 공개 결제에서는 부르지 않는다.
     */
    @PostMapping("/internal/v1/inventory/operations")
    ApiResponse<InventoryResponse> operateInventory(@RequestHeader(INTERNAL_KEY_HEADER) String internalKey,
                                                    @RequestBody InventoryRequest request);
}
