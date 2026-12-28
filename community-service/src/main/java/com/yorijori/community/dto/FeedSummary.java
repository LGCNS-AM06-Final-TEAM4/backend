package com.yorijori.community.dto;

import java.util.List;

/** 피드 목록 항목. 금액은 원 단위 정수다. */
public record FeedSummary(
        String feedId,
        String imageUrl,
        String title,
        int itemCount,
        long totalAmount,
        List<String> hashtags,
        String authorNickname,
        int likeCount) {
}
