package com.yorijori.catalog.dto;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.time.Instant;
import java.util.List;

public record ProductCopyResponse(List<Item> items, String nextCursor, boolean hasNext) {
    /** API-CAT-I01의 항목에 deletedAt을 더한 형식. 삭제되지 않은 상품은 deletedAt이 null이다. */
    public record Item(@JsonUnwrapped ProductBatchResponse.Item product, Instant deletedAt) {}
}
