package com.yorijori.catalog.config;

import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("catalog.search")
public record SearchProperties(String tokenKey, String dictionaryVersion, Set<String> allergenCodes,
        boolean ingredientDataReady, String ingredientDictionaryVersion,
        String preferenceUrl) {
    public SearchProperties {
        allergenCodes = allergenCodes == null ? Set.of() : Set.copyOf(allergenCodes);
    }
}
