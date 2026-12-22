package com.yorijori.preference.dto;

import java.util.List;

public record OnboardingRequest(
        String shoppingType,
        List<String> shoppingSituations,
        Allergy allergy,
        List<String> cannotEatSemanticIds,
        String householdSize,
        String cookingFrequency,
        List<String> favoriteFoodIds
) {
    public record Allergy(Boolean none, List<String> allergenCodes, List<String> customAllergens) {}

    public List<String> ingredients() {
        return cannotEatSemanticIds == null ? List.of() : cannotEatSemanticIds;
    }
}
