package com.yorijori.community.dto;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.community.domain.SearchText;

/** 피드 검색 조건. null인 조건은 걸지 않는다. 검색어 세 개는 정리한 값이다. */
public record FeedSearch(String keyword, String hashtag, String brand, Situation situation, PriceRange priceRange,
                         Headcount headcount) {

    /** 조건 없음. 게시된 피드 전체다. */
    public static final FeedSearch NONE = new FeedSearch(null, null, null, null, null, null);

    private static final int MAX_KEYWORD_LENGTH = 30;

    public static FeedSearch of(String keyword, String hashtag, String brand, Situation situation,
                                String priceRange, Headcount headcount) {
        // 이모지도 한 글자로 센다
        if (keyword != null && keyword.codePointCount(0, keyword.length()) > MAX_KEYWORD_LENGTH) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        return new FeedSearch(SearchText.normalizeHashtag(keyword), SearchText.normalizeHashtag(hashtag),
                SearchText.normalize(brand), situation, PriceRange.from(priceRange), headcount);
    }

    /** 필터를 뺀 검색 조건만. 연관 해시태그는 필터를 바꿔도 같아야 한다. */
    public FeedSearch withoutFilters() {
        return new FeedSearch(keyword, hashtag, brand, null, null, null);
    }

    public boolean hasText() {
        return keyword != null || hashtag != null || brand != null;
    }
}
