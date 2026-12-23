package com.yorijori.catalog.dto;

import com.yorijori.catalog.domain.SaleStatus;
import java.math.BigDecimal;
import java.util.List;

public record ProductBatchResponse(List<Item> items, List<String> notFoundIds) {
    public record Item(String productId, String name, String brand, List<String> imageUrls, String imageVersion,
                       Long price, Long discountPrice, Integer discountRate, BigDecimal rating, Long reviewCount,
                       Double popularityScore, SaleStatus saleStatus, Boolean soldOut, String categoryId,
                       List<String> categoryPath, String modeScope, String semanticId, List<Allergen> allergens,
                       List<Ingredient> ingredients, List<Attribute> attributes, String dictionaryVersion,
                       String catalogVersion, String sourceRevision) {}

    public record Allergen(String allergenCode, String relationType, String verificationStatus) {}
    public record Ingredient(String semanticId, String name) {}
    public record Attribute(String attributeId, String kind, String value) {}
}
