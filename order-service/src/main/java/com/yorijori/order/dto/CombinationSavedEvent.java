package com.yorijori.order.dto;

import com.yorijori.order.domain.InvalidEventException;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;

/** EVT-005 조합 임시 저장·저장 요청의 payload (팀 API 명세서 '서비스 간 연동'). */
public record CombinationSavedEvent(String eventId, String userId, String combinationId, String action, Long version,
                                    String situationKey, String mode, Integer servings, String title, String imageUrl,
                                    List<Item> items, String occurredAt) {

    public record Item(String productId, String skuId, Integer quantity, String role) {}

    /**
     * 값 확인. 길이는 DDL 컬럼 크기. UNSAVE는 삭제만 해서 구성이 없어도 된다.
     * 길이는 글자(코드 포인트) 수로 센다: 이모지 🍎는 1자. combination(Python len)·PostgreSQL VARCHAR와 같은 기준이다.
     * String.length()는 UTF-16 단위라 이모지를 2자로 세어, combination이 통과시킨 이름을 order가 버릴 수 있다.
     */
    public void validate() {
        text("eventId", eventId, 64);
        text("userId", userId, 64);
        text("combinationId", combinationId, 64);
        check(action != null && Set.of("DRAFT", "SAVE", "UNSAVE").contains(action), "action: DRAFT, SAVE, UNSAVE 중 하나");
        check(version != null && version >= 0, "version: 0 이상");
        occurredTime();
        if (action.equals("UNSAVE") && !hasComposition()) {
            return;
        }
        text("situationKey", situationKey, 100);
        check("COOK".equals(mode) || "PREPARED".equals(mode), "mode: COOK, PREPARED 중 하나");
        check(servings != null && servings >= 1, "servings: 1 이상");
        text("title", title, 255);
        check(hasComposition(), "items: 1개 이상");
        for (Item i : items) {
            check(i != null, "items: 빈 줄");
            text("items.productId", i.productId(), 64);
            check(i.skuId() == null || chars(i.skuId()) <= 64, "items.skuId: 64자 이하");
            check(i.quantity() != null && i.quantity() >= 1, "items.quantity: 1 이상");
            check("MAIN".equals(i.role()) || "SIDE".equals(i.role()), "items.role: MAIN, SIDE 중 하나");
        }
    }

    public boolean hasComposition() {
        return items != null && !items.isEmpty();
    }

    public OffsetDateTime occurredTime() {
        try {
            return OffsetDateTime.parse(occurredAt);
        } catch (DateTimeParseException | NullPointerException e) {
            throw new InvalidEventException("occurredAt: ISO-8601 시각 (예: 2026-12-19T01:00:00Z)");
        }
    }

    private static void text(String name, String value, int max) {
        check(value != null && !value.isBlank() && chars(value) <= max, name + ": 1~" + max + "자");
    }

    /** 글자 수. 이모지처럼 UTF-16 두 단위로 된 글자도 1자로 센다. */
    private static int chars(String value) {
        return value.codePointCount(0, value.length());
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw new InvalidEventException(message);
        }
    }
}
