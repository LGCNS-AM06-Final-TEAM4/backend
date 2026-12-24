package com.yorijori.preference.client;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.security.ServiceRequestAuth;
import java.util.List;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

@FeignClient(name="catalog-service", url="${clients.catalog.url:}")
public interface WishCatalogApi {
    record Request(List<String> productIds) {}
    record Batch(List<Item> items, List<String> notFoundIds) {}
    record Attribute(String attributeId) {}
    record Item(String productId, String name, List<String> imageUrls, Long price, Long discountPrice,
                Boolean soldOut, String categoryId, List<Attribute> attributes, String dictionaryVersion) {}

    @PostMapping("/internal/v1/products/batch")
    ApiResponse<Batch> batch(@RequestHeader(ServiceRequestAuth.INTERNAL_HEADER) String key, @RequestBody Request request);
}
