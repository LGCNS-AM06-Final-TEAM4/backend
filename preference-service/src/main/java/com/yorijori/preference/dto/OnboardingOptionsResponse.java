package com.yorijori.preference.dto;

import java.util.List;

public record OnboardingOptionsResponse(
        List<ShoppingType> shoppingTypes,
        List<Choice> shoppingSituations,
        List<Ingredient> cannotEatIngredients,
        List<String> householdSizes,
        List<Choice> cookingFrequencies,
        List<Food> foodCards
) {
    public record ShoppingType(String code, String label, String description) {}
    public record Choice(String code, String label) {}
    public record Food(String foodId, String name) {}
    public record Ingredient(String semanticId, String name) {}
}
