package com.yorijori.catalog.dto;

import com.yorijori.catalog.domain.SaleStatus;
import com.yorijori.catalog.domain.SearchProduct.Allergen;
import java.math.BigDecimal;
import java.util.List;

public record CandidateResponse(List<Item> items) {
    public record Item(String productId, String name, String brand, List<String> imageUrls, String imageVersion,
            Long price, Long discountPrice, Integer discountRate, BigDecimal rating, Long reviewCount,
            Double popularityScore, SaleStatus saleStatus, Boolean soldOut, String categoryId,
            List<String> categoryPath, String modeScope, String semanticId, List<Allergen> allergens,
            List<Ingredient> ingredients, List<Attribute> attributes, String dictionaryVersion,
            String catalogVersion, String sourceRevision) {}
    public record Ingredient(String semanticId, String name) {}
    public record Attribute(String attributeId, String kind, String value) {}
}
