package com.yorijori.catalog.dto;

import com.yorijori.catalog.domain.SaleStatus;
import java.math.BigDecimal;
import java.util.List;

public record ProductDetailResponse(
        String productId,
        String brand,
        String name,
        String description,
        List<String> imageUrls,
        Long price,
        Long discountPrice,
        Integer discountRate,
        String detailText,
        String ingredientsText,
        String allergensText,
        String storageText,
        List<String> detailImageUrls,
        List<Option> options,
        SaleStatus saleStatus,
        Boolean soldOut,
        BigDecimal rating,
        Long reviewCount
) {

    public record Option(String skuId, String optionName, Long price, SaleStatus saleStatus) {}
}
