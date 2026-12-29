package com.yorijori.community.dto;

import java.util.List;

/** API-COM-017 응답. 게시된 피드가 없으면 items는 빈 배열이다. */
public record PopularCombinationsResponse(List<Item> items) {

    /** 금액은 원 단위 정수다. */
    public record Item(
            String feedId,
            String imageUrl,
            String title,
            int itemCount,
            long totalAmount,
            int likeCount) {

        public static Item of(FeedSummary feed) {
            return new Item(feed.feedId(), feed.imageUrl(), feed.title(), feed.itemCount(), feed.totalAmount(),
                    feed.likeCount());
        }
    }
}
