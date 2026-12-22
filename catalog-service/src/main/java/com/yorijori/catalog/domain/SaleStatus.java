package com.yorijori.catalog.domain;

public enum SaleStatus {
    ON_SALE, SOLD_OUT, UNKNOWN;

    public static SaleStatus from(Boolean soldOut) {
        if (soldOut == null) {
            return UNKNOWN;
        }
        return soldOut ? SOLD_OUT : ON_SALE;
    }

    public SaleStatus optionStatus(String status) {
        if (this == SOLD_OUT || "SOLD_OUT".equals(status)) {
            return SOLD_OUT;
        }
        return this == ON_SALE && "ON_SALE".equals(status) ? ON_SALE : UNKNOWN;
    }
}
