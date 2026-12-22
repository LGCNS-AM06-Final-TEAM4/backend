package com.yorijori.catalog.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.json.JsonMapper;

class HomeCategoryMapperTest {

    @Test
    void allPathsMatchApprovedCategoryCounts() throws IOException {
        var json = JsonMapper.builder().build();
        var mapper = new HomeCategoryMapper(json);
        var counts = new HashMap<String, Integer>();
        try (var input = new ClassPathResource("home-categories.json").getInputStream()) {
            for (Row row : json.readValue(input, Row[].class)) {
                var id = mapper.resolve(row.department(), row.path(), null).orElseThrow();
                assertThat(id).isEqualTo(row.homeCategoryId());
                counts.merge(id, 1, Integer::sum);
            }
        }

        assertThat(counts).isEqualTo(Map.ofEntries(
                Map.entry("meat_egg", 47), Map.entry("seafood", 38),
                Map.entry("vegetable", 67), Map.entry("rice_noodle_tofu", 33),
                Map.entry("dairy", 20), Map.entry("side_deli", 35),
                Map.entry("convenience_meal", 58), Map.entry("snack_dessert", 65),
                Map.entry("fruit_nut", 34), Map.entry("beverage_coffee", 41),
                Map.entry("health_food", 51), Map.entry("seasoning_oil", 51)));
    }

    @Test
    void preservesFullPathAndRejectsUnknownOrConflictingInputs() throws IOException {
        var mapper = new HomeCategoryMapper(JsonMapper.builder().build());
        var path = List.of("생수/음료", "음료/주스", "두유/식물성 음료");
        assertThat(mapper.resolve("18-생수_음료", path, "유제품")).contains("dairy");
        assertThat(mapper.resolve("18-생수_음료", path, "음료·커피")).isEmpty();
        assertThat(mapper.resolve("18-생수_음료", List.of("생수/음료", "신규"), null)).isEmpty();
        assertThat(mapper.resolve("기타", path, null)).isEmpty();
        assertThat(mapper.resolve("11-밀키트", List.of("밀키트", "떡볶이", "기타 떡볶이"), ""))
                .contains("convenience_meal");
    }

    private record Row(String department, List<String> path, String homeCategoryId) {}
}
