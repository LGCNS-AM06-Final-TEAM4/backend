package com.yorijori.preference.config;

import com.yorijori.preference.dto.OnboardingOptionsResponse.Ingredient;
import com.yorijori.preference.domain.CatalogRelease;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

// 검수된 상품-재료 연결을 받은 항목만 노출한다. 상품 속성 번호는 재료 ID로 쓰지 않는다.
@ConfigurationProperties("preference.onboarding")
public record OnboardingProperties(List<Ingredient> ingredients, String ingredientReleaseVersion) {
    public OnboardingProperties {
        ingredients = ingredients == null ? List.of() : List.copyOf(ingredients);
        if (ingredients.stream().map(Ingredient::semanticId).distinct().count() != ingredients.size()
                || ingredients.stream().anyMatch(i -> i.semanticId() == null || i.semanticId().isBlank()
                        || i.semanticId().length() > 30 || i.name() == null || i.name().isBlank()
                        || i.name().length() > 255)) {
            throw new IllegalArgumentException("온보딩 재료 ID와 이름을 확인하세요.");
        }
        // 재료 목록을 검수한 적재판. 없으면 직접 등록의 근거를 미확인으로 남긴다.
        ingredientReleaseVersion = ingredientReleaseVersion == null || ingredientReleaseVersion.isBlank()
                ? null : ingredientReleaseVersion;
        if (ingredientReleaseVersion != null && !ingredientReleaseVersion.matches(CatalogRelease.INGREDIENT_RELEASE)) {
            throw new IllegalArgumentException("온보딩 재료 적재판을 확인하세요.");
        }
    }
}
