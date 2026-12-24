package com.yorijori.preference.domain;

import java.util.List;

public record WishProduct(String productId, String name, String imageUrl, Long price, Long discountPrice,
                          Boolean soldOut, String categoryId, List<String> attributeIds, String dictionaryVersion) {
    public Integer discountRate() {
        if (price == null || price <= 0 || discountPrice == null || discountPrice > price) return null;
        return (int) ((price - discountPrice) * 100 / price);
    }
}
