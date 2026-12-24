package com.yorijori.preference.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 두 ID 체계의 대응이 검수된 사전 판만 명시적으로 등록한다. */
@ConfigurationProperties("preference.context")
public record ContextPantryProperties(List<Mapping> seasonings) {
    public record Mapping(String dictionaryVersion, String pantryItemId, String seasoningId) {}

    public ContextPantryProperties {
        seasonings = seasonings == null ? List.of() : List.copyOf(seasonings);
    }
}
