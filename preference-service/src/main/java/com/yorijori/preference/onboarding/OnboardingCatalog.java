package com.yorijori.preference.onboarding;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@EnableConfigurationProperties(OnboardingCatalog.Dictionary.class)
class OnboardingCatalog {

    static final String VERSION = "v1";
    static final String ALLERGEN_VERSION = "ADR-0001-2026-12-18-FINAL";

    record ShoppingType(String code, String label, String description) {}
    record Choice(String code, String label) {}
    record Food(String foodId, String name) {}
    record Ingredient(String semanticId, String name) {}
    record Allergen(String allergenCode, String name, boolean isMajor) {}
    record SearchResult(int totalCount, List<Allergen> items) {}
    record Options(List<ShoppingType> shoppingTypes, List<Choice> shoppingSituations,
                   List<Ingredient> cannotEatIngredients, List<String> householdSizes,
                   List<Choice> cookingFrequencies, List<Food> foodCards) {}

    // 검수된 상품-재료 연결을 받은 항목만 노출한다. 상품 속성 번호는 재료 ID로 쓰지 않는다.
    @ConfigurationProperties("preference.onboarding")
    record Dictionary(List<Ingredient> ingredients) {
        Dictionary {
            ingredients = ingredients == null ? List.of() : List.copyOf(ingredients);
            if (ingredients.stream().map(Ingredient::semanticId).distinct().count() != ingredients.size()
                    || ingredients.stream().anyMatch(i -> i.semanticId() == null || i.semanticId().isBlank()
                    || i.semanticId().length() > 30 || i.name() == null || i.name().isBlank() || i.name().length() > 255)) {
                throw new IllegalArgumentException("온보딩 재료 ID와 이름을 확인하세요.");
            }
        }
    }

    private final Options options;

    OnboardingCatalog(Dictionary dictionary) {
        options = new Options(
                List.of(new ShoppingType("STUDENT", "간식 찾는 학생", "간식 / 소용량"),
                        new ShoppingType("FAMILY", "가족 식사 담당", "반찬 / 아이 도시락"),
                        new ShoppingType("PARTY", "모임 / 파티 준비", "플래터, 안주, 음료"),
                        new ShoppingType("SINGLE", "혼자 먹는 1인 가구", "1인분 / 밀키트"),
                        new ShoppingType("HEALTH", "건강 / 다이어트", "샐러드, 저당, 고단백")),
                List.of(new Choice("SOLO", "혼밥"), new Choice("KIDS_LUNCH", "아이 도시락"),
                        new Choice("HOME_PARTY", "홈파티"), new Choice("GATHERING", "회식 / 모임"),
                        new Choice("LATE_NIGHT", "야식"), new Choice("DIET", "다이어트"),
                        new Choice("PICNIC", "캠핑 / 소풍")),
                dictionary.ingredients(),
                List.of("ONE", "TWO", "THREE_FOUR", "FIVE_PLUS"),
                List.of(new Choice("RARELY", "거의 안 해요"), new Choice("WEEKLY_1_2", "주 1~2번"),
                        new Choice("WEEKLY_3_5", "주 3~5번"), new Choice("DAILY", "거의 매일")),
                List.of(new Food("KOREAN", "한식"), new Food("BUNSIK", "분식"),
                        new Food("CONVENIENCE", "만두 / 간편식"), new Food("PARTY", "파티 / 홈파티"),
                        new Food("DESSERT", "간식 / 디저트"), new Food("LUNCH_BOX", "도시락")));
    }

    // 공유 상품 v1.0.0 코드 중 화면에 대응하는 항목. 들깨는 참깨와 구분해 직접 입력으로 보존한다.
    private static final List<Allergen> ALLERGENS = List.of(
            new Allergen("EGG", "달걀", true), new Allergen("MILK", "우유", true),
            new Allergen("WHEAT", "밀", true), new Allergen("BUCKWHEAT", "메밀", true),
            new Allergen("SOY", "대두", true), new Allergen("PEANUT", "땅콩", true),
            new Allergen("WALNUT", "호두", true), new Allergen("PINE_NUT", "잣", true),
            new Allergen("SHRIMP", "새우", true), new Allergen("CRAB", "게", false),
            new Allergen("MACKEREL", "고등어", false), new Allergen("PEACH", "복숭아", false),
            new Allergen("TOMATO", "토마토", false), new Allergen("SESAME", "참깨", false),
            new Allergen("ALMOND", "아몬드", false), new Allergen("CASHEW", "캐슈너트", false),
            new Allergen("CHICKEN", "닭고기", false), new Allergen("PORK", "돼지고기", false),
            new Allergen("BEEF", "쇠고기", false), new Allergen("SQUID", "오징어", false),
            new Allergen("SHELLFISH", "조개류 전체", false), new Allergen("SULFITE", "아황산류", false));

    Options options() {
        return options;
    }

    SearchResult search(String keyword) {
        String term = keyword.strip();
        var items = ALLERGENS.stream().filter(a -> a.name().contains(term)).toList();
        return new SearchResult(items.size(), items);
    }

    Allergen allergen(String code) {
        return ALLERGENS.stream().filter(a -> a.allergenCode().equals(code)).findFirst()
                .orElseThrow(() -> new BusinessException(CommonErrorCode.VALIDATION_ERROR));
    }

    Ingredient ingredient(String id) {
        return options.cannotEatIngredients().stream().filter(i -> i.semanticId().equals(id)).findFirst()
                .orElseThrow(() -> new BusinessException(CommonErrorCode.VALIDATION_ERROR));
    }
}
