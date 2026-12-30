package com.yorijori.catalog.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.json.JsonMapper;

class SubcategoryMapperTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static List<Row> rows(String file) throws IOException {
        try (var input = new ClassPathResource(file).getInputStream()) {
            return List.of(JSON.readValue(input, Row[].class));
        }
    }

    @Test
    void approvedTableCoversEveryHomeCategoryPath() throws IOException {
        var mapper = new SubcategoryMapper(JSON);
        var rows = rows("subcategories.json");
        Set<String> ids = new HashSet<>();
        int held = 0;
        for (Row row : rows) {
            var id = mapper.resolve(row.department(), row.path());
            assertThat(id.orElse(null)).isEqualTo(row.subcategoryId());
            if (id.isPresent()) ids.add(id.get());
            else held++;
        }
        assertThat(rows).hasSize(540);
        assertThat(ids).hasSize(144);
        assertThat(held).isEqualTo(3);
        // 홈 분류에만 새 경로를 넣고 소분류를 빠뜨리면 그 상품이 취향 카드에서 조용히 빠진다.
        assertThat(rows).extracting(Row::key).containsExactlyInAnyOrderElementsOf(
                rows("home-categories.json").stream().map(Row::key).toList());
    }

    @Test
    void sameKindSharesAnIdAndUnknownPathStaysEmpty() throws IOException {
        var mapper = new SubcategoryMapper(JSON);
        assertThat(mapper.resolve("11-밀키트", List.of("밀키트", "떡볶이", "기타 떡볶이"))).contains("sub-0039");
        assertThat(mapper.resolve("11-밀키트", List.of("밀키트", "떡볶이", "고추장 베이스"))).contains("sub-0039");
        assertThat(mapper.resolve("11-밀키트", List.of("밀키트", "떡볶이"))).isEmpty();
        assertThat(mapper.resolve("기타", List.of("밀키트", "떡볶이", "기타 떡볶이"))).isEmpty();
        assertThat(mapper.resolve(null, null)).isEmpty();
    }

    private record Row(String department, List<String> path, String subcategoryId, String homeCategoryId) {
        List<Object> key() {
            return List.of(department, path);
        }
    }
}
