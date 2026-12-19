package com.yorijori.common.response;

import java.util.List;

/** 커서 방식 목록 응답. 홈 카드(API-PREF-011·012)는 형식이 달라 쓰지 않습니다. */
public record CursorPage<T>(List<T> items, String nextCursor, boolean hasNext) {

    public CursorPage {
        items = List.copyOf(items);
        if (hasNext != (nextCursor != null)) {
            throw new IllegalArgumentException("nextCursor는 다음 페이지가 있을 때만 있어야 합니다.");
        }
    }

    public static <T> CursorPage<T> of(List<T> items, String nextCursor) {
        return new CursorPage<>(items, nextCursor, nextCursor != null);
    }
}
