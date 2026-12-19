package com.yorijori.order.dto;

import com.yorijori.order.domain.InvalidEventException;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;

/** EVT-006 상품 변경 이벤트의 payload (팀 API 명세서 '서비스 간 연동'). */
public record ProductChangedEvent(String eventId, String loadBatchId, String catalogVersion,
                                  List<Product> products, String changedAt) {

    public static final String CREATED = "CREATED";
    public static final String UPDATED = "UPDATED";
    public static final String DELETED = "DELETED";
    private static final Set<String> CHANGE_TYPES = Set.of(CREATED, UPDATED, DELETED);

    public record Product(String productId, String changeType, Long sourceRevision,
                          String name, String brand, String department, String categoryId, String categoryLeaf,
                          String imageUrl, String productUrl, String unit,
                          BigDecimal price, BigDecimal discountPrice,
                          Boolean soldOut, Boolean recommendable, String modeScope, String semanticId,
                          List<AllergenLabel> allergenLabels, Long reviewCount, BigDecimal averageRating,
                          List<String> attributeIds) {}

    public record AllergenLabel(String allergenCode, String relationType, String verificationStatus) {}

    public ProductChangedEvent withDefaults(String fallbackEventId, String fallbackChangedAt) {
        String eid = (eventId == null || eventId.isBlank()) ? fallbackEventId : eventId;
        String at = (changedAt == null || changedAt.isBlank()) ? fallbackChangedAt : changedAt;
        if (eid == eventId && at == changedAt) {
            return this;
        }
        return new ProductChangedEvent(eid, loadBatchId, catalogVersion, products, at);
    }

    public void validate() {
        text("eventId", eventId, 64);
        optionalText("loadBatchId", loadBatchId, 64);
        text("catalogVersion", catalogVersion, 100);
        changedTime();
        check(products != null && !products.isEmpty(), "products: 1개 이상");
        for (Product p : products) {
            check(p != null, "products: 빈 항목");
            text("products.productId", p.productId(), 64);
            check(p.changeType() != null && CHANGE_TYPES.contains(p.changeType()),
                    "products.changeType: CREATED, UPDATED, DELETED 중 하나");
            check(p.sourceRevision() != null && p.sourceRevision() >= 0, "products.sourceRevision: 0 이상");
            if (!DELETED.equals(p.changeType())) {
                check(p.name() != null && !p.name().isBlank(), "products.name: 필수");
            }
            optionalText("products.brand", p.brand(), 255);
            optionalText("products.department", p.department(), 100);
            optionalText("products.categoryLeaf", p.categoryLeaf(), 100);
            optionalText("products.modeScope", p.modeScope(), 20);
            optionalText("products.semanticId", p.semanticId(), 30);
        }
    }

    public OffsetDateTime changedTime() {
        try {
            return OffsetDateTime.parse(changedAt);
        } catch (DateTimeParseException | NullPointerException e) {
            throw new InvalidEventException("changedAt: ISO-8601 시각 (예: 2026-12-19T14:00:00+09:00)");
        }
    }

    public String aggregateId() {
        if (loadBatchId != null && !loadBatchId.isBlank()) {
            return loadBatchId;
        }
        return catalogVersion.length() <= 64 ? catalogVersion : catalogVersion.substring(0, 64);
    }

    public long maxRevision() {
        return products.stream().mapToLong(Product::sourceRevision).max().orElse(0L);
    }

    private static void text(String name, String value, int max) {
        check(value != null && !value.isBlank() && value.length() <= max, name + ": 1~" + max + "자");
    }

    private static void optionalText(String name, String value, int max) {
        check(value == null || value.length() <= max, name + ": " + max + "자 이하");
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw new InvalidEventException(message);
        }
    }
}
