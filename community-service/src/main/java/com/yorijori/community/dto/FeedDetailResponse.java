package com.yorijori.community.dto;

import java.time.Instant;
import java.util.List;

/** API-COM-002 응답. 금액은 원 단위 정수다. */
public record FeedDetailResponse(
        String feedId,
        List<String> imageUrls,
        String title,
        String intro,
        Instant sharedAt,
        Author author,
        List<String> hashtags,
        String situation,
        Integer servings,
        int likeCount,
        boolean likedByMe,
        boolean bookmarkedByMe,
        boolean isMine,
        List<FeedDetail.Item> items,
        long totalAmount,
        long soldOutCount) {

    public record Author(String nickname, String profileImageUrl) {
    }

    public static FeedDetailResponse of(FeedDetail feed, String profileImageUrl, String userId) {
        FeedDetail.Post post = feed.post();
        return new FeedDetailResponse(
                post.feedId(), feed.imageUrls(), post.title(), post.intro(), post.sharedAt(),
                new Author(post.authorNickname(), profileImageUrl),
                feed.hashtags(), post.situation(), post.servings(),
                post.likeCount(), post.likedByMe(), post.bookmarkedByMe(), post.authorUserId().equals(userId),
                feed.items(),
                feed.items().stream().filter(item -> !item.soldOut())
                        .mapToLong(item -> item.discountPrice() * item.quantity()).sum(),
                feed.items().stream().filter(FeedDetail.Item::soldOut).count());
    }
}
