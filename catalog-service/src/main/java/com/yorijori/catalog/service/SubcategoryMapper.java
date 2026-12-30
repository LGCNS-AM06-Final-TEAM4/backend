package com.yorijori.catalog.service;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** 소분류 경로대응표 v1.0(subcategories.json). 취향 카드에서 같은 품목이 이어지지 않게 하는 데만 쓴다. */
@Component
public class SubcategoryMapper {
    private final Map<CategoryPath, String> subcategories;

    public SubcategoryMapper(JsonMapper mapper) throws IOException {
        var mappings = new HashMap<CategoryPath, String>();
        Set<CategoryPath> seen = new HashSet<>();
        try (var input = new ClassPathResource("subcategories.json").getInputStream()) {
            for (Mapping row : mapper.readValue(input, Mapping[].class)) {
                var key = new CategoryPath(row.department(), List.copyOf(row.path()));
                String id = row.subcategoryId();
                if (!seen.add(key) || id != null && !id.matches("sub-[0-9]{4}")) {
                    throw new IllegalStateException("잘못되거나 중복된 소분류 경로 " + key);
                }
                if (id != null) {
                    mappings.put(key, id);
                }
            }
        }
        subcategories = Map.copyOf(mappings);
    }

    /** 부문과 전체 경로가 모두 같은 줄만 쓴다. 보류한 경로와 새 경로는 짐작하지 않고 비워 둔다. */
    public Optional<String> resolve(String department, List<String> path) {
        return path == null ? Optional.empty() : Optional.ofNullable(subcategories.get(new CategoryPath(department, path)));
    }

    private record CategoryPath(String department, List<String> path) {}

    private record Mapping(String department, List<String> path, String subcategoryId) {}
}
