package com.yorijori.catalog.service;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public class HomeCategoryMapper {

    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("meat_egg", "고기·달걀"), Map.entry("seafood", "해산물"),
            Map.entry("vegetable", "채소"), Map.entry("rice_noodle_tofu", "쌀·면·두부"),
            Map.entry("dairy", "유제품"), Map.entry("side_deli", "반찬·델리"),
            Map.entry("convenience_meal", "간편식·밀키트"), Map.entry("snack_dessert", "간식·디저트"),
            Map.entry("fruit_nut", "과일·견과"), Map.entry("beverage_coffee", "음료·커피"),
            Map.entry("health_food", "건강식품"), Map.entry("seasoning_oil", "양념·오일"));

    private final Map<CategoryPath, String> categories;

    public HomeCategoryMapper(JsonMapper mapper) throws IOException {
        // 홈분류 경로대응표 v1.0의 부문, 전체 경로, 홈 ID 세 열만 사용한다.
        var mappings = new HashMap<CategoryPath, String>();
        try (var input = new ClassPathResource("home-categories.json").getInputStream()) {
            for (Mapping row : mapper.readValue(input, Mapping[].class)) {
                var key = new CategoryPath(row.department(), List.copyOf(row.path()));
                if (row.department().isBlank() || row.path().isEmpty() || row.path().stream().anyMatch(String::isBlank)
                        || !LABELS.containsKey(row.homeCategoryId())
                        || mappings.putIfAbsent(key, row.homeCategoryId()) != null) {
                    throw new IllegalStateException("잘못되거나 중복된 홈 분류 경로 " + key);
                }
            }
        }
        categories = Map.copyOf(mappings);
    }

    // 미등록 경로와 기존 칩 충돌은 부문 기본값으로 채우지 않고 검수 대상으로 남긴다.
    public Optional<String> resolve(String department, List<String> path, String homeChip) {
        String id = categories.get(new CategoryPath(department, path));
        return Optional.ofNullable(id)
                .filter(value -> homeChip == null || homeChip.isBlank() || LABELS.get(value).equals(homeChip));
    }

    private record CategoryPath(String department, List<String> path) {}

    private record Mapping(String department, List<String> path, String homeCategoryId) {}
}
