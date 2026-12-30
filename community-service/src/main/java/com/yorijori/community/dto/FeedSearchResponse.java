package com.yorijori.community.dto;

import java.util.List;

/** API-COM-007 응답. totalCount는 조건에 맞는 전체 피드 수다. 마지막 묶음이면 nextCursor는 null이다. */
public record FeedSearchResponse(
        long totalCount,
        List<FeedSummary> items,
        List<String> relatedHashtags,
        String nextCursor,
        boolean hasNext) {
}
