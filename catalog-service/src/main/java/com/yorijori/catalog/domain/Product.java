package com.yorijori.catalog.domain;

import java.math.BigDecimal;

public record Product(
        String productId,
        String name,
        String brand,
        String descriptionText,
        String imageUrl,
        String ingredientsText,
        String allergensText,
        String storageText,
        BigDecimal listPriceKrw,
        BigDecimal priceKrw,
        Boolean isSoldOut,
        BigDecimal sourceAverageRating,
        Long sourceReviewCount,
        String catalogVersion,
        long sourceRevision
) {

    public String description() {
        if (descriptionText == null) {
            return null;
        }
        return descriptionText.lines().map(String::strip).filter(line -> !line.isEmpty()).findFirst().orElse(null);
    }

    public record Image(String imageKind, String imageUrl) {}

    public record Option(String skuId, String optionName, BigDecimal priceKrw, String saleStatus) {}
}
