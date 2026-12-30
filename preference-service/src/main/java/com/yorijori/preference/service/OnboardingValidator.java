package com.yorijori.preference.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.domain.OnboardingConstraint;
import com.yorijori.preference.dto.OnboardingRequest;
import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
class OnboardingValidator {

    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");

    private final OnboardingCatalog catalog;

    OnboardingValidator(OnboardingCatalog catalog) {
        this.catalog = catalog;
    }

    List<OnboardingConstraint> validate(OnboardingRequest request) {
        var options = catalog.options();
        var shoppingSituations = request.shoppingSituations();
        var favoriteFoodIds = request.favoriteFoodIds();
        String householdSize = request.householdSize();
        require(options.shoppingTypes().stream().anyMatch(t -> t.code().equals(request.shoppingType())));
        require(householdSize != null && options.householdSizes().contains(householdSize));
        require(options.cookingFrequencies().stream().anyMatch(c -> c.code().equals(request.cookingFrequency())));
        require(shoppingSituations != null && !shoppingSituations.isEmpty()
                && shoppingSituations.stream().allMatch(s ->
                        options.shoppingSituations().stream().anyMatch(c -> c.code().equals(s))));
        require(favoriteFoodIds != null && !favoriteFoodIds.isEmpty()
                && favoriteFoodIds.stream().allMatch(id ->
                        options.foodCards().stream().anyMatch(f -> f.foodId().equals(id))));
        return constraints(request.allergy(), request.ingredients());
    }

    List<OnboardingConstraint> constraints(OnboardingRequest.Allergy allergy, List<String> ingredients) {
        require(allergy != null && allergy.none() != null
                && allergy.allergenCodes() != null && allergy.customAllergens() != null);
        require(allergy.none() == (allergy.allergenCodes().isEmpty() && allergy.customAllergens().isEmpty()));

        Map<String, OnboardingConstraint> constraints = new LinkedHashMap<>();
        for (String code : allergy.allergenCodes()) {
            var item = catalog.allergen(code);
            constraints.put("code:" + code, new OnboardingConstraint("ALLERGEN", code, item.name(), null,
                    "MAPPED", OnboardingCatalog.ALLERGEN_VERSION));
        }
        for (String raw : allergy.customAllergens()) {
            require(raw != null && raw.codePointCount(0, raw.length()) <= 255
                    && raw.codePoints().noneMatch(Character::isISOControl));
            String name = SPACE.matcher(Normalizer.normalize(raw, Normalizer.Form.NFC)).replaceAll(" ").strip();
            require(!name.isEmpty() && name.codePointCount(0, name.length()) <= 255);
            constraints.putIfAbsent("raw:" + name, new OnboardingConstraint("ALLERGEN", null, name, raw, "UNMAPPED", null));
        }
        for (String id : ingredients) {
            var item = catalog.ingredient(id);
            constraints.put("ingredient:" + id, new OnboardingConstraint("INGREDIENT", id, item.name(), null, null,
                    catalog.ingredientRelease()));
        }
        return List.copyOf(constraints.values());
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
    }
}
