package com.yorijori.order.client;

import com.yorijori.common.response.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;

import java.util.List;

/**
 * 커뮤니티 서비스 내부 API. url이 비어 있으면 Eureka에서 community-service를 찾는다.
 * 내부 API라 X-Internal-Key 헤더에 INTERNAL_API_KEY 값을 넣어 보낸다 (없으면 community가 401).
 */
@FeignClient(name = "community-service", url = "${clients.community.url:}")
public interface CommunityApi {

    /** 응답 중 쓰는 필드만. servings: 피드 인원 (없으면 null). */
    record FeedComposition(String feedId, String title, String imageUrl, String authorNickname,
                           Integer servings, List<FeedItem> items) {}

    record FeedItem(String productId, Integer quantity) {}

    /** API-COM-I01 피드 조합 구성 조회. 응답은 공통 형식, data가 FeedComposition. */
    @GetMapping("/internal/v1/feeds/{feedId}/composition")
    ApiResponse<FeedComposition> getComposition(@RequestHeader(CatalogApi.INTERNAL_KEY_HEADER) String internalKey,
                                                @PathVariable("feedId") String feedId);
}
