package com.yorijori.community.controller;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.community.config.ApiPaths;
import com.yorijori.community.config.LoginInterceptor;
import com.yorijori.community.dto.BookmarkResponse;
import com.yorijori.community.dto.FeedDetailResponse;
import com.yorijori.community.dto.FeedListResponse;
import com.yorijori.community.dto.FeedSort;
import com.yorijori.community.dto.PopularCombinationsResponse;
import com.yorijori.community.service.FeedService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "피드", description = "피드 목록·상세 조회, 저장·해제")
@io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "성공")
@io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "UNAUTHORIZED (로그인 필요)",
        content = @Content(schema = @Schema(implementation = ApiResponse.class)))
@RestController
@RequestMapping(ApiPaths.FEEDS)
@RequiredArgsConstructor
public class FeedController {

    private final FeedService feedService;

    @Operation(summary = "API-COM-001 피드 목록 조회",
            description = "POPULAR는 좋아요 많은 순(같으면 최신순), LATEST는 게시 최신순입니다. itemCount는 품절 상품도 센 상품 종류 수이고, "
                    + "totalAmount는 품절 상품을 뺀 판매가 × 수량 합계입니다. 사진이 없으면 imageUrl은 null입니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
            description = "VALIDATION_ERROR (sort·size·cursor 값 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @GetMapping
    public ApiResponse<FeedListResponse> getFeeds(
            @RequestParam(defaultValue = "POPULAR") FeedSort sort,
            @Parameter(description = "이전 응답의 nextCursor. 첫 묶음이면 보내지 않습니다. 같은 sort에서만 쓸 수 있습니다.")
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(50) int size) {
        return ApiResponse.ok(feedService.getFeeds(sort, cursor, size));
    }

    @Operation(summary = "API-COM-017 AI 장보기 인기 조합 조회",
            description = "순서와 itemCount·totalAmount는 API-COM-001의 POPULAR와 같습니다. 피드가 size보다 적으면 있는 만큼, "
                    + "없으면 빈 배열을 줍니다. 사진이 없으면 imageUrl은 null입니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
            description = "VALIDATION_ERROR (size 값 오류)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @GetMapping("/popular-combinations")
    public ApiResponse<PopularCombinationsResponse> getPopularCombinations(
            @RequestParam(defaultValue = "10") @Min(1) @Max(50) int size) {
        return ApiResponse.ok(feedService.getPopularCombinations(size));
    }

    @Operation(summary = "API-COM-002 피드 상세 조회",
            description = "price는 정가, discountPrice는 판매가입니다. totalAmount는 품절 상품을 뺀 판매가 × 수량 합계이고, "
                    + "soldOutCount는 품절된 상품 종류 수입니다. 작성자 사진 조회에 실패하면 profileImageUrl은 null입니다. "
                    + "purchaseCombinationId는 본인 글일 때만 있고, 남의 글이면 null입니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "FEED_NOT_FOUND (없거나 게시 상태가 아닌 피드)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @GetMapping("/{feedId}")
    public ApiResponse<FeedDetailResponse> getDetail(@PathVariable String feedId,
                                                     @RequestHeader(LoginInterceptor.USER_ID_HEADER) String userId) {
        return ApiResponse.ok(feedService.getDetail(feedId, userId));
    }

    @Operation(summary = "API-COM-005 피드 저장",
            description = "다른 사람의 피드를 저장합니다. 이미 저장한 피드여도 200입니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
            description = "CANNOT_BOOKMARK_OWN_FEED (본인 피드)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "FEED_NOT_FOUND (없거나 게시 상태가 아닌 피드)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @PutMapping("/{feedId}/bookmark")
    public ApiResponse<BookmarkResponse> bookmark(@PathVariable String feedId,
                                                  @RequestHeader(LoginInterceptor.USER_ID_HEADER) String userId) {
        feedService.bookmark(feedId, userId);
        return ApiResponse.ok(new BookmarkResponse(feedId, true));
    }

    @Operation(summary = "API-COM-006 피드 저장 해제", description = "저장하지 않은 피드여도 200입니다.")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
            description = "FEED_NOT_FOUND (없거나 게시 상태가 아닌 피드)",
            content = @Content(schema = @Schema(implementation = ApiResponse.class)))
    @DeleteMapping("/{feedId}/bookmark")
    public ApiResponse<BookmarkResponse> cancelBookmark(@PathVariable String feedId,
                                                        @RequestHeader(LoginInterceptor.USER_ID_HEADER) String userId) {
        feedService.cancelBookmark(feedId, userId);
        return ApiResponse.ok(new BookmarkResponse(feedId, false));
    }
}
