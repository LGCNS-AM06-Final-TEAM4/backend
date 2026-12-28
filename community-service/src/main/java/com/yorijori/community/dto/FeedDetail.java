package com.yorijori.community.dto;

import java.time.Instant;
import java.util.List;

/** 게시 상태인 피드 하나와, 조회한 사용자의 반응 여부. */
public record FeedDetail(Post post, List<String> imageUrls, List<String> hashtags, List<Item> items) {

    public record Post(
            String feedId,
            String authorUserId,
            String authorNickname,
            String purchaseCombinationId,
            String title,
            String intro,
            Instant sharedAt,
            String situation,
            Integer servings,
            int likeCount,
            boolean likedByMe,
            boolean bookmarkedByMe) {
    }

    /** price는 정가, discountPrice는 판매가다. 상품 복사본이 없으면 둘 다 null이다. */
    public record Item(
            String productId,
            String name,
            String imageUrl,
            int quantity,
            Long price,
            Long discountPrice,
            boolean soldOut) {
    }
}
