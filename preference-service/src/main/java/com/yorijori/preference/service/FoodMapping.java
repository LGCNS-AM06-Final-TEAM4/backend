package com.yorijori.preference.service;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 배포 시 한 번 읽는 온보딩 전용 판. 상품 속성이나 행동 학습 입력은 변경하지 않는다. */
@Component
@Slf4j
final class FoodMapping {
    enum Mode { OFF, OBSERVE, ACTIVE }

    private record Entry(String revision, String type, Set<String> required, Set<String> foods) {
        boolean matches(JsonNode item) {
            if (item == null || !revision.equals(item.path("productVersion").asString(null))
                    || !type.equals(item.path("productTypeId").asString(null))) return false;
            var attributes = new HashSet<String>();
            item.path("attributeIds").forEach(id -> attributes.add(id.asString()));
            return attributes.containsAll(required);
        }
    }

    private record Release(String catalog, String dictionary, String version, Map<String,Entry> entries) {}

    private final Mode mode;
    private final Release release;
    // 발행판 교체 후 이전 상품 전체를 계속 보관하지 않는다.
    private volatile WeakReference<CatalogIndex.View> validated = new WeakReference<>(null);

    FoodMapping(@Value("${preference.food-mapping.mode:OFF}") Mode mode,
                @Value("${preference.food-mapping.file:}") String file,
                @Value("${preference.food-mapping.sha256:}") String digest,
                OnboardingCatalog catalog) {
        this.mode = mode;
        Release loaded = null;
        if (mode != Mode.OFF) {
            try {
                var bytes = Files.readAllBytes(Path.of(file));
                require(CatalogVerifier.sha256(bytes).equals(digest));
                var foods = catalog.options().foodCards().stream().map(f -> f.foodId()).collect(Collectors.toSet());
                loaded = parse(bytes, foods);
            } catch (IOException | RuntimeException e) {
                log.warn("온보딩 음식 매핑 사용 불가, 추가 가점 0 ({})", e.getClass().getSimpleName());
            }
        }
        release = loaded;
    }

    private static Release parse(byte[] bytes, Set<String> known) {
        var root = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build().readTree(bytes);
        require("1".equals(text(root, "schemaVersion")));
        var rows = root.path("entries");
        require(rows.isArray() && !rows.isEmpty());
        Map<String,Entry> entries = new HashMap<>();
        for (var row : rows) {
            var revision = text(row, "productVersion");
            var foods = ids(row.path("foodIds"));
            require(revision.matches("0|[1-9][0-9]*") && known.containsAll(foods));
            var entry = new Entry(revision, text(row, "productTypeId"),
                    ids(row.path("requiredAttributeIds")), foods);
            require(entries.put(text(row, "productId"), entry) == null);
        }
        return new Release(text(root, "catalogVersion"), text(root, "dictionaryVersion"),
                text(root, "mappingVersion"), Map.copyOf(entries));
    }

    private static String text(JsonNode node, String key) {
        var value = node.path(key);
        require(value.isString() && !value.asString().isBlank() && value.asString().equals(value.asString().strip()));
        return value.asString();
    }

    private static Set<String> ids(JsonNode array) {
        require(array.isArray() && !array.isEmpty());
        var result = new HashSet<String>();
        for (var id : array) require(id.isString() && !id.asString().isBlank() && result.add(id.asString()));
        return Set.copyOf(result);
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("invalid food mapping");
    }

    // 요청이 잡은 불변 View 한 판에 대해 검증한다. 일부만 일치하는 판은 활성화하지 않는다.
    private boolean compatible(CatalogIndex.View view) {
        if (release == null || !release.catalog.equals(view.state().version())
                || !release.dictionary.equals(view.state().dictionary())) return false;
        if (validated.get() == view) return true;
        for (var pair : release.entries.entrySet()) {
            if (!pair.getValue().matches(view.personal().get(pair.getKey()))) return false;
        }
        validated = new WeakReference<>(view);
        return true;
    }

    record Scoring(Mode mode, String version, Set<String> favorites, long likes, Map<String,Entry> entries) {
        double dynamic(String id) {
            var entry = entries.get(id);
            return entry != null && !Collections.disjoint(entry.foods, favorites)
                    ? 2.5 / Math.max(10L, likes) : 0.0;
        }
    }

    Scoring scoring(CatalogIndex.View view, List<String> favorites, long likes) {
        if (favorites.isEmpty() || !compatible(view)) return new Scoring(mode, null, Set.of(), likes, Map.of());
        return new Scoring(mode, release.version, Set.copyOf(favorites), likes, release.entries);
    }
}
