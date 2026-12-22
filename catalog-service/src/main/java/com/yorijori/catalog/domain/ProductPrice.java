package com.yorijori.catalog.domain;

import java.math.BigDecimal;

public record ProductPrice(Long listPrice, Long salePrice) {

    public static ProductPrice from(BigDecimal listPrice, BigDecimal salePrice) {
        return new ProductPrice(won(listPrice), won(salePrice));
    }

    public static Long won(BigDecimal amount) {
        // 원본 NUMERIC(14,2) 범위에서 정수 원만 표시한다.
        if (amount == null || amount.signum() < 0 || amount.stripTrailingZeros().scale() > 0) {
            return null;
        }
        return amount.longValueExact();
    }

    public Integer discountRate() {
        if (listPrice == null || listPrice == 0 || salePrice == null || salePrice > listPrice) {
            return null;
        }
        return (int) ((listPrice - salePrice) * 100 / listPrice);
    }
}
