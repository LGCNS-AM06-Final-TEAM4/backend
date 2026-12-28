package com.yorijori.preference.config;

import java.util.*;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 사전별로 검수한 선호 음식 매핑과 한 줄 문구만 사용한다. */
@ConfigurationProperties("preference.ranking")
public record RankingProperties(String dictionaryVersion, String mappingVersion, Map<String,List<String>> foods,
                                String templateVersion, Map<String,String> messages) {
    public RankingProperties {
        foods = foods == null ? Map.of() : Map.copyOf(foods);
        messages = messages == null ? Map.of() : Map.copyOf(messages);
    }

    public Set<String> mapped(String dictionary, List<String> favorites) {
        if (!dictionary.equals(dictionaryVersion) || mappingVersion == null || mappingVersion.isBlank()) return Set.of();
        var ids = new HashSet<String>();
        for (var food : favorites) ids.addAll(foods.getOrDefault(food,List.of()));
        return ids;
    }

    public String message(String dictionary, String id) {
        if (!dictionary.equals(dictionaryVersion) || templateVersion == null || templateVersion.isBlank()) return null;
        var line = messages.get(id);
        return line == null || line.isBlank() || line.lines().count() != 1 || !line.equals(line.strip()) ? null : line;
    }
}
