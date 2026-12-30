package com.yorijori.preference.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.config.OnboardingProperties;
import com.yorijori.preference.dto.OnboardingRequest;
import java.util.List;
import org.junit.jupiter.api.Test;

class OnboardingValidatorTest {

    private final OnboardingCatalog catalog = new OnboardingCatalog(new OnboardingProperties(null, null));
    private final OnboardingValidator validator = new OnboardingValidator(catalog);

    private OnboardingRequest form(boolean none, List<String> codes, List<String> raw, List<String> ingredients) {
        return new OnboardingRequest("STUDENT", List.of("SOLO"),
                new OnboardingRequest.Allergy(none, codes, raw), ingredients,
                "ONE", "RARELY", List.of("DESSERT"));
    }

    @Test
    void unverifiedIngredientsAreNeitherOfferedNorAccepted() {
        assertThat(catalog.options().cannotEatIngredients()).isEmpty();
        assertThat(validator.validate(form(true, List.of(), List.of(), List.of()))).isEmpty();
        assertInvalid(form(true, List.of(), List.of(), List.of("3855")));
    }

    @Test
    void allergyMustMatchSelection() {
        assertInvalid(form(false, List.of(), List.of(), List.of()));
        assertInvalid(form(true, List.of("EGG"), List.of(), List.of()));
        assertInvalid(form(true, List.of(), List.of("들깨"), List.of()));
        assertInvalid(form(false, null, List.of(), List.of()));
    }

    @Test
    void comparisonUsesNfcAndWhitespaceButRetainsFirstRawValue() {
        var constraints = validator.validate(form(false, List.of("EGG"),
                List.of("  달걀  가루 ", "달걀 가루", "달걀"), List.of()));
        assertThat(constraints).hasSize(3);
        assertThat(constraints.get(0).id()).isEqualTo("EGG");
        assertThat(constraints.get(1).name()).isEqualTo("달걀 가루");
        assertThat(constraints.get(1).raw()).isEqualTo("  달걀  가루 ");
        assertThat(constraints.get(2).mapping()).isEqualTo("UNMAPPED");
        assertThat(constraints.get(2).id()).isNull();
    }

    @Test
    void unicodeLengthIsCountedInCodePoints() {
        String raw = "🍏".repeat(255);
        assertThat(validator.validate(form(false, List.of(), List.of(raw), List.of()))).hasSize(1);
        assertInvalid(form(false, List.of(), List.of(raw + "a"), List.of()));
    }

    private void assertInvalid(OnboardingRequest request) {
        assertThatThrownBy(() -> validator.validate(request))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(CommonErrorCode.VALIDATION_ERROR));
    }
}
