package com.yorijori.preference.client;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.security.ServiceRequestAuth;
import java.util.List;
import java.util.Map;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.cloud.openfeign.SpringQueryMap;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@FeignClient(name="catalog-service", contextId="preferenceSnapshot", url="${clients.catalog.url:}")
public interface CatalogSnapshotApi {
    @GetMapping("/internal/v2/catalog/recommendation-snapshot")
    ApiResponse<JsonNode> snapshot(@RequestHeader(ServiceRequestAuth.INTERNAL_HEADER) String key,
                                   @SpringQueryMap Map<String,String> query);

    @GetMapping("/internal/v1/products")
    ApiResponse<JsonNode> copies(@RequestHeader(ServiceRequestAuth.INTERNAL_HEADER) String key,
                                 @SpringQueryMap Map<String,String> query);

    record DisplayRequest(List<String> productIds) {}

    @PostMapping("/internal/v1/products/display-batch")
    ApiResponse<JsonNode> display(@RequestHeader(ServiceRequestAuth.INTERNAL_HEADER) String key,
                                  @RequestBody DisplayRequest request);
}
