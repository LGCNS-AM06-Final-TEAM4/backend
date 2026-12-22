package com.yorijori.community.dto;

import java.math.BigDecimal;
import tools.jackson.databind.JsonNode;

/** EVT-006 payload의 products 한 건. price는 정가, discountPrice는 판매가다. */
public record ChangedProduct(
        String productId,
        ChangeType changeType,
        Long sourceRevision,
        String name,
        String brand,
        String department,
        String categoryLeaf,
        String imageUrl,
        String productUrl,
        String unit,
        BigDecimal price,
        BigDecimal discountPrice,
        Boolean soldOut,
        Boolean recommendable,
        String modeScope,
        String semanticId,
        JsonNode allergenLabels,
        Long reviewCount,
        BigDecimal averageRating) {

    public enum ChangeType { CREATED, UPDATED, DELETED }
}
