package com.yorijori.preference.dto;

import com.yorijori.common.event.EventEnvelope;
import com.yorijori.common.event.InvalidEventException;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 검증을 마친 EVT-006. 상품마다 가장 높은 판만 남기고 삭제와 변경을 나눈다.
 * 예외 메시지는 격리 스트림에 남으므로 받은 값을 넣지 않는다.
 */
public record ProductChangedEvent(String catalogVersion, OffsetDateTime changedAt, List<JsonNode> changed,
                                  List<JsonNode> deleted) {
    private static final String SCHEMA_VERSION = "1";
    private static final long MAX_WON = 999_999_999_999L; // product_snapshot의 NUMERIC(14,2)
    private static final Map<String, Integer> TEXTS = Map.of("brand", 255, "department", 100, "categoryId", 64,
            "categoryLeaf", 100, "imageUrl", Integer.MAX_VALUE, "productUrl", Integer.MAX_VALUE,
            "unit", Integer.MAX_VALUE, "modeScope", 20, "semanticId", 30);
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    public static ProductChangedEvent from(EventEnvelope event) {
        check(SCHEMA_VERSION.equals(event.schemaVersion()), "지원하지 않는 schemaVersion");
        JsonNode payload = JSON.readTree(event.payload());
        String version = text(payload, "catalogVersion", 100);
        JsonNode products = payload.path("products");
        check(products.isArray() && !products.isEmpty(), "products가 비었거나 배열이 아님");
        Map<String, JsonNode> latest = new HashMap<>();
        for (JsonNode product : products) {
            validate(product);
            latest.merge(product.get("productId").asString(), product,
                    (a, b) -> revision(b) > revision(a) ? b : a);
        }
        List<JsonNode> changed = new ArrayList<>();
        List<JsonNode> deleted = new ArrayList<>();
        latest.values().forEach(product -> (isDeleted(product) ? deleted : changed).add(product));
        return new ProductChangedEvent(version, changedAt(payload), changed, deleted);
    }

    private static void validate(JsonNode product) {
        text(product, "productId", 64);
        check(Set.of("CREATED", "UPDATED", "DELETED").contains(text(product, "changeType", 10)), "changeType 형식 오류");
        JsonNode revision = product.path("sourceRevision");
        check(revision.isIntegralNumber() && revision.canConvertToLong() && revision.asLong() >= 0,
                "sourceRevision 형식 오류");
        if (isDeleted(product)) return;
        text(product, "name", Integer.MAX_VALUE);
        TEXTS.forEach((name, max) -> check(!product.hasNonNull(name)
                || product.get(name).isString() && product.get(name).asString().length() <= max, name + " 형식 오류"));
        for (String name : List.of("price", "discountPrice", "reviewCount")) {
            JsonNode value = product.path(name);
            check(!product.hasNonNull(name) || value.isIntegralNumber() && value.canConvertToLong()
                    && value.asLong() >= 0 && value.asLong() <= MAX_WON, name + " 형식 오류");
        }
        check(!product.hasNonNull("averageRating") || product.get("averageRating").isNumber()
                && product.get("averageRating").asDouble() >= 0, "averageRating 형식 오류");
        for (String name : List.of("soldOut", "recommendable")) {
            check(!product.hasNonNull(name) || product.get(name).isBoolean(), name + " 형식 오류");
        }
        for (String name : List.of("allergenLabels", "attributeIds")) {
            check(!product.hasNonNull(name) || product.get(name).isArray(), name + " 형식 오류");
        }
    }

    private static boolean isDeleted(JsonNode product) {
        return "DELETED".equals(product.path("changeType").asString(""));
    }

    private static long revision(JsonNode product) {
        return product.get("sourceRevision").asLong();
    }

    private static OffsetDateTime changedAt(JsonNode payload) {
        try {
            return OffsetDateTime.parse(text(payload, "changedAt", 64));
        } catch (DateTimeException e) {
            throw new InvalidEventException("changedAt 형식 오류");
        }
    }

    private static String text(JsonNode node, String name, int max) {
        JsonNode value = node.path(name);
        check(value.isString() && !value.asString().isBlank() && value.asString().length() <= max, name + " 형식 오류");
        return value.asString();
    }

    private static void check(boolean valid, String reason) {
        if (!valid) throw new InvalidEventException(reason);
    }
}
