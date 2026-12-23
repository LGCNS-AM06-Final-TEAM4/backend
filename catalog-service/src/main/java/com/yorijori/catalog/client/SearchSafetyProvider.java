package com.yorijori.catalog.client;

import java.util.List;

public interface SearchSafetyProvider {
    Context current(String userId);
    record Context(List<String> allergenCodes, List<String> customAllergens,
            String dictionaryVersion, String constraintVersion) {}
}
