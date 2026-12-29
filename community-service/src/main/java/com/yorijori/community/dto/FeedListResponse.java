package com.yorijori.community.dto;

import java.util.List;

/** API-COM-001 응답. 마지막 묶음이면 nextCursor는 null이다. */
public record FeedListResponse(List<FeedSummary> items, String nextCursor, boolean hasNext) {
}
