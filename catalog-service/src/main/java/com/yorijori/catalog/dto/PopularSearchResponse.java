package com.yorijori.catalog.dto;

import java.time.Instant;
import java.util.List;

public record PopularSearchResponse(Instant aggregatedAt, List<Item> items) {
    public record Item(int rank, String productId, String name, String thumbnailUrl) {}
}
