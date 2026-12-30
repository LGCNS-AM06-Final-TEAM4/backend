package com.yorijori.community.dto;

/** 인원 필터. 인원이 min명 이상 max명 이하다. */
public enum Headcount {
    ONE(1, 1), TWO(2, 2), THREE_FOUR(3, 4), FIVE_PLUS(5, Integer.MAX_VALUE);

    private final int min;
    private final int max;

    Headcount(int min, int max) {
        this.min = min;
        this.max = max;
    }

    public int min() {
        return min;
    }

    public int max() {
        return max;
    }
}
