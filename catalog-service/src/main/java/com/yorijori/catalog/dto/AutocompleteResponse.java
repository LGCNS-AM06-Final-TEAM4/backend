package com.yorijori.catalog.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.UUID;

public record AutocompleteResponse(List<String> keywords, List<Product> products,
        @JsonInclude(JsonInclude.Include.NON_NULL) UUID queryId,
        @JsonInclude(JsonInclude.Include.NON_NULL) String selectionToken) {
    public record Product(String productId, String name, String imageUrl, Long price, Long discountPrice) {}
}
