package com.yorijori.order.client;

import com.yorijori.common.response.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

import java.util.List;

/** 커뮤니티 서비스 내부 API. url이 비어 있으면 Eureka에서 community-service를 찾는다. */
@FeignClient(name = "community-service", url = "${clients.community.url:}")
public interface CommunityApi {

    /** 응답 중 쓰는 필드만. */
    record FeedComposition(String feedId, String title, String imageUrl, String authorNickname,
                           List<FeedItem> items) {}

    record FeedItem(String productId, Integer quantity) {}

    /** API-COM-I01 피드 조합 구성 조회. 응답은 공통 형식, data가 FeedComposition. */
    @GetMapping("/internal/v1/feeds/{feedId}/composition")
    ApiResponse<FeedComposition> getComposition(@PathVariable("feedId") String feedId);
}
