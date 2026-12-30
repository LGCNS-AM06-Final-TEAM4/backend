package com.yorijori.community.dto;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.util.Arrays;

/** 금액대 필터. 피드의 totalAmount(원)가 min 이상 max 이하다. */
public enum PriceRange {
    UNDER_10K("UNDER_10K", 0, 10_000),
    FROM_10K_TO_30K("10K_30K", 10_001, 30_000),
    FROM_30K_TO_50K("30K_50K", 30_001, 49_999),
    OVER_50K("OVER_50K", 50_000, Long.MAX_VALUE);

    // API 값은 숫자로 시작해 enum 이름으로 쓸 수 없다
    private final String code;
    private final long min;
    private final long max;

    PriceRange(String code, long min, long max) {
        this.code = code;
        this.min = min;
        this.max = max;
    }

    /** 비어 있으면 null(조건 없음), 모르는 값이면 400이다. */
    public static PriceRange from(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return Arrays.stream(values()).filter(range -> range.code.equals(code)).findFirst()
                .orElseThrow(() -> new BusinessException(CommonErrorCode.VALIDATION_ERROR));
    }

    public long min() {
        return min;
    }

    public long max() {
        return max;
    }
}
