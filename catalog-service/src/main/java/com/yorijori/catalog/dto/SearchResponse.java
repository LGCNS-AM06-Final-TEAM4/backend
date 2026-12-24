package com.yorijori.catalog.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public record SearchResponse(long totalCount, List<Item> items, String nextCursor, boolean hasNext,
        @JsonInclude(JsonInclude.Include.NON_NULL) UUID queryId,
        @JsonInclude(JsonInclude.Include.NON_NULL) String selectionToken) {
    public record Item(String productId, String name, String brand, String imageUrl,
            Long price, Long discountPrice, Integer discountRate, BigDecimal rating, Long reviewCount, Boolean soldOut) {}
}
