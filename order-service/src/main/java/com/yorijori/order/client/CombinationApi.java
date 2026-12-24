package com.yorijori.order.client;

import com.yorijori.common.response.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/**
 * 조합 서비스 내부 API. Python 서비스라 Eureka에 등록되지 않아 주소(COMBINATION_SERVICE_URI)로 부른다.
 * 내부 API라 X-Internal-Key 헤더에 INTERNAL_API_KEY 값을 넣어 보낸다.
 */
@FeignClient(name = "combination-service", url = "${clients.combination.url}")
public interface CombinationApi {

    /** 응답 중 쓰는 필드만. */
    record Snapshot(String combinationId, String title, String imageUrl, Integer version,
                    String situationKey, String mode, Integer servings, // 명세 미포함(R-3 요청 중). 이름은 EVT-005와 맞춤
                    List<SnapshotItem> items, Integer allergyWarningCount) {}

    /** 명세 API-CMB-I01 items [{productId, skuId, quantity, role (MAIN | SIDE)}] */
    record SnapshotItem(String productId, String skuId, Integer quantity, String role) {}

    /** API-CMB-I01 조합 구성 스냅샷. 응답은 공통 형식, data가 Snapshot. */
    @GetMapping("/internal/v1/combinations/{combinationId}/snapshot")
    ApiResponse<Snapshot> getSnapshot(@RequestHeader(CatalogApi.INTERNAL_KEY_HEADER) String internalKey,
                                      @PathVariable("combinationId") String combinationId,
                                      @RequestParam("userId") String userId);
}
