package com.yorijori.preference.config;

import com.yorijori.preference.dto.OnboardingOptionsResponse.Ingredient;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

// 검수된 상품-재료 연결을 받은 항목만 노출한다. 상품 속성 번호는 재료 ID로 쓰지 않는다.
@ConfigurationProperties("preference.onboarding")
public record OnboardingProperties(List<Ingredient> ingredients) {
    public OnboardingProperties {
        ingredients = ingredients == null ? List.of() : List.copyOf(ingredients);
        if (ingredients.stream().map(Ingredient::semanticId).distinct().count() != ingredients.size()
                || ingredients.stream().anyMatch(i -> i.semanticId() == null || i.semanticId().isBlank()
                        || i.semanticId().length() > 30 || i.name() == null || i.name().isBlank()
                        || i.name().length() > 255)) {
            throw new IllegalArgumentException("온보딩 재료 ID와 이름을 확인하세요.");
        }
    }
}
