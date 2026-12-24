package com.yorijori.community.dto;

import java.util.List;

/** API-COM-I01 응답. imageUrl은 첫 번째 사진이고 없으면 null이다. servings는 인원이고 없으면 null이다. items는 게시할 때 저장한 구성이다. */
public record FeedComposition(
        String feedId,
        String title,
        String imageUrl,
        String authorNickname,
        Integer servings,
        List<Item> items) {

    public record Item(String productId, int quantity) {
    }
}
