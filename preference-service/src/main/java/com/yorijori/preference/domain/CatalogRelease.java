package com.yorijori.preference.domain;

import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** I05 원문은 해시 검증 후에도 일반 사본과 분리한다. */
public record CatalogRelease(String version, String hash, String dictionary, String ingredientRelease,
                             Map<String,Definition> definitions, List<JsonNode> items) {
    public static final String INGREDIENT_RELEASE = "ingredient-[0-9a-f]{64}";

    public record Definition(String scope, String kind, String value, boolean eligible) {}

    public static final class ValidationFailure extends IllegalStateException {
        private ValidationFailure(String reason) { super(reason); }
    }

    public static void check(boolean valid, String reason) {
        if (!valid) throw new ValidationFailure(reason);
    }

    public static String required(JsonNode node, String key) {
        var value = node.path(key);
        check(value.isString() && !value.asString().isBlank(), key);
        return value.asString();
    }
}
