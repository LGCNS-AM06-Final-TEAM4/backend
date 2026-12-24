package com.yorijori.community.controller;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.community.config.ApiPaths;
import com.yorijori.community.dto.FeedComposition;
import com.yorijori.community.service.FeedService;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 서비스 간 호출 전용. X-Internal-Key는 InternalKeyInterceptor가 확인한다. */
@RestController
@RequestMapping(ApiPaths.INTERNAL_FEEDS)
@RequiredArgsConstructor
public class InternalFeedController {

    private final FeedService feedService;

    @Operation(summary = "API-COM-I01 피드 조합 구성 조회")
    @GetMapping("/{feedId}/composition")
    public ApiResponse<FeedComposition> getComposition(@PathVariable String feedId) {
        return ApiResponse.ok(feedService.getComposition(feedId));
    }
}
