package com.yorijori.order.client;

import com.yorijori.common.response.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/** 조합 서비스 내부 API. Python 서비스라 Eureka에 등록되지 않아 주소(COMBINATION_SERVICE_URI)로 부른다. */
@FeignClient(name = "combination-service", url = "${clients.combination.url}")
public interface CombinationApi {

    /** 응답 중 쓰는 필드만. */
    record Snapshot(String combinationId, String title, String imageUrl, Integer version,
                    String situationKey, String cookMode, Integer headcount,
                    List<SnapshotItem> items, Integer allergyWarningCount) {}

    record SnapshotItem(String productId, Integer quantity, String section) {}

    /** API-CMB-I01 조합 구성 스냅샷. 응답은 공통 형식, data가 Snapshot. */
    @GetMapping("/internal/v1/combinations/{combinationId}/snapshot")
    ApiResponse<Snapshot> getSnapshot(@PathVariable("combinationId") String combinationId, @RequestParam("userId") String userId);
}
