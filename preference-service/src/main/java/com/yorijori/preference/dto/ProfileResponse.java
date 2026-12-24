package com.yorijori.preference.dto;

import java.util.List;
import java.util.Set;
import com.yorijori.preference.dto.OnboardingOptionsResponse.Food;
import com.yorijori.preference.dto.OnboardingOptionsResponse.Ingredient;

public record ProfileResponse(String householdSize, String cookingFrequency, Allergy allergy,
                              List<Ingredient> cannotEatIngredients, ReadOnly readOnly,
                              List<Custom> customAllergenEntries, List<Entry> cannotEatEntries) {
    public record Allergy(boolean none, List<Allergen> allergens, List<String> customAllergens) {}
    public record Allergen(String allergenCode, String name) {}
    public record Custom(String constraintId, String rawInput, String mappingStatus, String allergenCode) {}
    public record Entry(String semanticId, String name, Set<String> sources) {}
    public record ReadOnly(String shoppingType, List<Food> favoriteFoods) {}
    public record Versioned(long version, long epoch, ProfileResponse body) {}
    public record Search(List<String> allergenCodes, List<String> customAllergens,
                         String dictionaryVersion, String constraintVersion) {}
}
