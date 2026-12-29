package com.yorijori.catalog.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.tuple;

import com.yorijori.catalog.domain.IngredientImportPlan.Current;
import com.yorijori.catalog.dto.IngredientImportFile;
import com.yorijori.catalog.dto.IngredientImportFile.Ingredient;
import com.yorijori.catalog.dto.IngredientImportFile.Link;
import com.yorijori.catalog.dto.IngredientImportFile.Product;
import com.yorijori.catalog.exception.IngredientImportException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class IngredientImportPlanTest {
    private static final Current CURRENT = new Current(true, true, Map.of("001", "batch-1", "1", "batch-1"),
            Set.of("9817"), Map.of("SEM-OLD", "우유"));
    private static final Ingredient SHRIMP = ingredient("SEM-SHRIMP", "새우", "APPROVED");
    private static final Ingredient CANDIDATE = ingredient("SEM-CRAB", "홍게", "UNAPPROVED");

    private static Ingredient ingredient(String id, String name, String status, String... aliases) {
        return new Ingredient(id, name, status, List.of(aliases));
    }

    private static Product verified(String id, String label, Link... links) {
        return new Product(id, "VERIFIED", label, "reviewer-1", "2026-12-29T00:00:00Z", List.of(links));
    }

    private static IngredientImportFile file(List<Ingredient> ingredients, Product... products) {
        return new IngredientImportFile("ingredient-import-1", "attribute-1", "batch-1", ingredients, List.of(products));
    }

    private static List<String> errors(IngredientImportFile file) {
        return errors(file, CURRENT);
    }

    private static List<String> errors(IngredientImportFile file, Current current) {
        var error = catchThrowableOfType(IngredientImportException.class, () -> IngredientImportPlan.of(file, current));
        assertThat(error).as("거부해야 하는 파일").isNotNull();
        return error.errors();
    }

    @Test
    void excludesUnapprovedRowsAndSeparatesUnknownFromConfirmedEmpty() {
        var plan = IngredientImportPlan.of(file(List.of(ingredient("SEM-SHRIMP", " 새우 ", "APPROVED", "Shrimp"), CANDIDATE),
                verified("001", "정제수, 설탕"),
                new Product("1", "UNVERIFIED", null, null, null, List.of(new Link("SEM-CRAB", "상품명"), new Link("SEM-SHRIMP", null)))),
                CURRENT);

        assertThat(plan.ingredients()).containsExactly(new IngredientImportPlan.Ingredient("SEM-SHRIMP", "새우", "새우"));
        assertThat(plan.aliases()).containsExactly(new IngredientImportPlan.Alias("SEM-SHRIMP", "Shrimp", "shrimp"));
        assertThat(plan.links()).isEmpty();
        assertThat(plan.reviews()).extracting(IngredientImportPlan.Review::productId, IngredientImportPlan.Review::ingredientInfoStatus,
                IngredientImportPlan.Review::ingredientIds).containsExactly(tuple("001", "COMPLETE", List.of()), tuple("1", "INCOMPLETE", null));
        assertThat(List.of(plan.excludedIngredients(), plan.excludedProducts(), plan.excludedLinks())).containsExactly(1, 1, 2);
    }

    @Test
    void rejectsBadDictionaryRows() {
        assertThat(errors(file(List.of(SHRIMP, SHRIMP)))).singleElement().asString().contains("semanticId 중복");
        assertThat(errors(file(List.of(SHRIMP, ingredient("9817", "대게", "APPROVED"))))).singleElement().asString().contains("상품 속성 ID");
        assertThat(errors(file(List.of(SHRIMP, ingredient("한글 ID", "대게", "APPROVED"))))).singleElement().asString().contains("잘못된 semanticId");
        assertThat(errors(file(List.of(SHRIMP, ingredient("SEM-1", " ", "APPROVED"))))).singleElement().asString().contains("잘못된 표준명");
        assertThat(errors(file(List.of(SHRIMP, ingredient("SEM-1", "대게", "승인"))))).singleElement().asString().contains("approvalStatus");
        assertThat(errors(file(List.of(CANDIDATE)))).singleElement().asString().contains("승인한 재료가 없음");
        // 같은 ID의 뜻을 바꾸지 않는다.
        assertThat(errors(file(List.of(ingredient("SEM-OLD", "두유", "APPROVED"))))).singleElement().asString().contains("새 semanticId");
    }

    @Test
    void rejectsNamesSharedByTwoIngredientsEvenWhenSpacingDiffers() {
        assertThat(errors(file(List.of(ingredient("SEM-1", "홍게", "APPROVED", "붉은 대게"), ingredient("SEM-2", "대게", "APPROVED", "붉은대게")))))
                .singleElement().asString().contains("붉은대게", "SEM-1", "겹침");
        assertThat(errors(file(List.of(ingredient("SEM-1", "셀러리", "APPROVED", "샐러리", "샐러리"))))).singleElement().asString().contains("별칭 중복");
        // 한 재료의 띄어쓰기 변형은 둘 다 검색에 쓴다.
        assertThat(IngredientImportPlan.of(file(List.of(ingredient("SEM-1", "올리브유", "APPROVED", "올리브오일", "올리브 오일"))), CURRENT).aliases())
                .hasSize(2);
    }

    @Test
    void rejectsBadProductRowsAndEvidence() {
        var shrimp = List.of(SHRIMP, CANDIDATE);
        assertThat(errors(file(shrimp, verified("404", "새우")))).singleElement().asString().contains("없거나 삭제된 상품");
        var mixed = new Current(true, true, Map.of("001", "batch-1", "2", "batch-0"), Set.of(), Map.of());
        assertThat(errors(file(shrimp, verified("2", "새우")), mixed)).singleElement().asString().contains("상품 데이터 버전이 다름");
        assertThat(errors(file(shrimp, verified("001", "새우"), verified("001", "새우")))).singleElement().asString().contains("productId 중복");
        assertThat(errors(file(shrimp, verified("001", "새우", new Link("SEM-X", "새우"))))).singleElement().asString().contains("파일에 없는 재료");
        assertThat(errors(file(shrimp, verified("001", "홍게", new Link("SEM-CRAB", "홍게"))))).singleElement().asString().contains("승인하지 않은 재료");
        assertThat(errors(file(shrimp, verified("001", "새우", new Link("SEM-SHRIMP", "새우"), new Link("SEM-SHRIMP", "새우")))))
                .singleElement().asString().contains("재료 중복");
        assertThat(errors(file(shrimp, verified("001", "한우 등심", new Link("SEM-SHRIMP", "새우살"))))).singleElement().asString().contains("근거가 원재료 표시에 없음");
        assertThat(errors(file(shrimp, verified("001", " ")))).singleElement().asString().contains("labelText");
        assertThat(errors(file(shrimp, new Product("001", "VERIFIED", "새우", "r", "2026-12-29", List.of())))).singleElement().asString().contains("reviewedAt");
        // 재료 목록이 없는 것을 빈 목록으로 보지 않는다.
        assertThat(errors(file(shrimp, new Product("001", "VERIFIED", "새우", "r", "2026-12-29T00:00:00Z", null)))).hasSize(1);
        assertThat(errors(file(shrimp, new Product("001", null, "새우", "r", "2026-12-29T00:00:00Z", List.of())))).singleElement().asString().contains("reviewStatus");
    }

    @Test
    void checksTheVersionOfProductsMissingFromTheFile() {
        var stale = new Current(true, true, Map.of("001", "batch-2", "1", "batch-2"), Set.of(), Map.of());
        assertThat(errors(file(List.of(SHRIMP)), stale)).singleElement().asString().contains("파일에 없는 상품 2개", "batch-1");
        var mixed = new Current(true, true, Map.of("001", "batch-1", "1", "batch-2"), Set.of(), Map.of());
        assertThat(errors(file(List.of(SHRIMP), verified("001", "정제수")), mixed)).singleElement().asString().contains("파일에 없는 상품 1개");
        var none = new Current(true, true, Map.of(), Set.of(), Map.of());
        assertThat(errors(file(List.of(SHRIMP)), none)).singleElement().asString().contains("현재 상품이 없음");
        // 버전이 같으면 아직 검수한 상품이 없는 파일도 받는다.
        assertThat(IngredientImportPlan.of(file(List.of(SHRIMP)), CURRENT).reviews()).isEmpty();
    }

    @Test
    void rejectsDictionaryThatProductsDoNotUse() {
        var allergen = new Current(true, false, CURRENT.productVersions(), Set.of(), Map.of());
        assertThat(errors(file(List.of(SHRIMP)), allergen)).singleElement().asString().contains("속성 사전이 아님");
    }

    @Test
    void reportsEveryErrorTogether() {
        var unpublished = new Current(false, true, CURRENT.productVersions(), Set.of(), Map.of());
        assertThat(errors(new IngredientImportFile("v0", "d", "batch-1", List.of(SHRIMP), List.of(verified("404", "새우"))), unpublished)).hasSize(3);
        assertThat(errors(new IngredientImportFile("ingredient-import-1", "d", "batch-1", null, null))).contains("ingredients와 products는 필수");
    }
}
