package com.yorijori.preference.dto;

import java.util.List;

public record AllergenSearchResponse(int totalCount, List<Allergen> items) {
    public record Allergen(String allergenCode, String name, boolean isMajor) {}
}
