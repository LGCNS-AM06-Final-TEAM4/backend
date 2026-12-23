package com.yorijori.community.controller;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.community.config.ApiPaths;
import com.yorijori.community.config.LoginInterceptor;
import com.yorijori.community.dto.FeedDetailResponse;
import com.yorijori.community.service.FeedService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(ApiPaths.FEEDS)
@RequiredArgsConstructor
public class FeedController {

    private final FeedService feedService;

    /** API-COM-002 피드 상세 조회 */
    @GetMapping("/{feedId}")
    public ApiResponse<FeedDetailResponse> getDetail(@PathVariable String feedId,
                                                     @RequestHeader(LoginInterceptor.USER_ID_HEADER) String userId) {
        return ApiResponse.ok(feedService.getDetail(feedId, userId));
    }
}
