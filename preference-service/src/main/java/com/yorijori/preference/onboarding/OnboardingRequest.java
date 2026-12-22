package com.yorijori.preference.onboarding;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

record OnboardingRequest(String shoppingType, List<String> shoppingSituations, Allergy allergy,
                         List<String> cannotEatSemanticIds, String householdSize, String cookingFrequency,
                         List<String> favoriteFoodIds) {

    record Allergy(Boolean none, List<String> allergenCodes, List<String> customAllergens) {}
    record Constraint(String type, String id, String name, String raw, String mapping, String dictionary) {}

    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");

    List<String> ingredients() {
        return cannotEatSemanticIds == null ? List.of() : cannotEatSemanticIds;
    }

    List<Constraint> validate(OnboardingCatalog catalog) {
        var options = catalog.options();
        require(options.shoppingTypes().stream().anyMatch(t -> t.code().equals(shoppingType)));
        require(householdSize != null && options.householdSizes().contains(householdSize));
        require(options.cookingFrequencies().stream().anyMatch(c -> c.code().equals(cookingFrequency)));
        require(shoppingSituations != null && !shoppingSituations.isEmpty()
                && shoppingSituations.stream().allMatch(s ->
                options.shoppingSituations().stream().anyMatch(c -> c.code().equals(s))));
        require(favoriteFoodIds != null && !favoriteFoodIds.isEmpty()
                && favoriteFoodIds.stream().allMatch(id ->
                options.foodCards().stream().anyMatch(f -> f.foodId().equals(id))));
        require(allergy != null && allergy.none() != null
                && allergy.allergenCodes() != null && allergy.customAllergens() != null);
        require(allergy.none() == (allergy.allergenCodes().isEmpty() && allergy.customAllergens().isEmpty()));

        Map<String, Constraint> constraints = new LinkedHashMap<>();
        for (String code : allergy.allergenCodes()) {
            var item = catalog.allergen(code);
            constraints.put("code:" + code, new Constraint("ALLERGEN", code, item.name(), null,
                    "MAPPED", OnboardingCatalog.ALLERGEN_VERSION));
        }
        for (String raw : allergy.customAllergens()) {
            require(raw != null && raw.codePointCount(0, raw.length()) <= 255
                    && raw.codePoints().noneMatch(Character::isISOControl));
            String name = SPACE.matcher(Normalizer.normalize(raw, Normalizer.Form.NFC)).replaceAll(" ").strip();
            require(!name.isEmpty() && name.codePointCount(0, name.length()) <= 255);
            constraints.putIfAbsent("raw:" + name, new Constraint("ALLERGEN", null, name, raw, "UNMAPPED", null));
        }
        for (String id : ingredients()) {
            var item = catalog.ingredient(id);
            constraints.put("ingredient:" + id, new Constraint("INGREDIENT", id, item.name(), null, null, null));
        }
        return List.copyOf(constraints.values());
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
    }
}
