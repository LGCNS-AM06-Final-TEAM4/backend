package com.yorijori.catalog.dto;

import java.math.BigDecimal;
import java.util.List;

/** rating과 reviewCount는 원천이 준 상품 전체 값입니다. 받은 리뷰 본문 수(items)와 다를 수 있습니다. */
public record ProductReviewsResponse(BigDecimal rating, Long reviewCount, List<Review> items, String nextCursor,
        boolean hasNext) {

    /** reviewDate는 원천의 표기 그대로입니다. 형식이 정해져 있지 않습니다. */
    public record Review(String reviewId, BigDecimal rating, String content, String authorDisplay, String reviewDate,
            String sourceName) {}
}
