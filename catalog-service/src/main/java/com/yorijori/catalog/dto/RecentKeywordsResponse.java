package com.yorijori.catalog.dto;

import java.time.Instant;
import java.util.List;

public record RecentKeywordsResponse(List<Item> items) {
    public record Item(String keyword, Instant searchedAt) {}
}
