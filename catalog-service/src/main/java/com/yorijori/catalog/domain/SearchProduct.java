package com.yorijori.catalog.domain;

import java.math.BigDecimal;
import java.util.List;

public record SearchProduct(String productId, String name, String brand, String imageUrl,
        BigDecimal listPriceKrw, BigDecimal priceKrw, Boolean soldOut, BigDecimal rating, Long reviewCount,
        Double popularityScore, String categoryId, String categoryPath, String modeScope, String semanticId,
        String catalogVersion, long sourceRevision, List<Allergen> allergens) {
    public record Allergen(String allergenCode, String relationType, String verificationStatus) {}
}
