package com.yorijori.catalog.dto;

import com.yorijori.catalog.domain.SaleStatus;
import java.time.Instant;
import java.util.List;

public record ProductDisplayResponse(List<Item> items, List<String> missingProductIds) {
    public record Item(String productId, String productVersion, String name, String imageUrl, String imageVersion,
                       Price price, SaleStatus saleStatus, Instant observedAt) {}

    public record Price(long amount, String currency) {}
}
