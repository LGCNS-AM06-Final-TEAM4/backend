package com.yorijori.catalog.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.yorijori.catalog.domain.IngredientImportPlan.Evidence;
import com.yorijori.catalog.domain.IngredientImportPlan.Review;
import com.yorijori.catalog.domain.ReviewedIngredients.Link;
import com.yorijori.catalog.domain.ReviewedIngredients.Release;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReviewedIngredientsTest {
    private static final String AT = "2026-12-29T00:00:00Z";
    private static final Evidence EGG = new Evidence("INGREDIENT_LABEL", "달걀", "r", AT);

    private static Release release(String status, int links) {
        return new Release("ingredient-1", status, "attribute-1", "batch-1", Integer.toString(links));
    }

    private static Review complete(String productId) {
        return new Review(productId, "COMPLETE", "달걀, 우유", "r", AT);
    }

    private static Link link(String productId, String semanticId, Evidence evidence) {
        return new Link(productId, semanticId, true, "attribute-1", evidence);
    }

    private static ReviewedIngredients of(List<Review> reviews, Link... links) {
        return ReviewedIngredients.of(release("PUBLISHED", links.length), reviews, List.of(links));
    }

    @Test
    void separatesConfirmedEmptyFromUnknown() {
        var result = of(List.of(complete("a"), complete("empty"), new Review("unknown", "INCOMPLETE", null, null, null),
                new Review("noEvidence", "COMPLETE", null, null, null)),
                link("a", "egg", EGG), link("unknown", "egg", EGG), link("noRow", "egg", EGG));
        assertThat(result).isEqualTo(new ReviewedIngredients(Map.of("a", List.of("egg"), "empty", List.of()), null));
    }

    @Test
    void oneInvalidLinkDropsTheWholeProductOnly() {
        for (Link bad : List.of(new Link("a", "milk", false, "attribute-1", EGG), new Link("a", "milk", true, "old", EGG),
                link("a", "milk", new Evidence(null, null, null, null)), link("a", "milk", new Evidence("INGREDIENT_LABEL", " ", "r", AT)),
                link("a", "milk", new Evidence("INGREDIENT_LABEL", "새우", "r", AT)),
                link("a", "milk", new Evidence("PRODUCT_NAME", "달걀", "r", AT)),
                link("a", "milk", new Evidence("INGREDIENT_LABEL", "달걀", "other", AT)),
                link("a", "milk", new Evidence("INGREDIENT_LABEL", "달걀", "r", "2026-12-30T00:00:00Z")))) {
            var result = of(List.of(complete("a"), complete("b")), link("a", "egg", EGG), bad, link("b", "egg", EGG));
            assertThat(result.byProduct()).as(bad.toString()).isEqualTo(Map.of("b", List.of("egg")));
            assertThat(result.problem()).contains("1개", "[a]");
        }
    }

    @Test
    void missingOrExtraLinksMakeEverythingUnknown() {
        for (int recorded : List.of(0, 2)) {
            var result = ReviewedIngredients.of(release("PUBLISHED", recorded), List.of(complete("a")), List.of(link("a", "egg", EGG)));
            assertThat(result.byProduct()).isEmpty();
            assertThat(result.problem()).contains("연결 수");
        }
    }

    @Test
    void releaseMustBePublishedForTheSameDictionaryAndCatalog() {
        assertThat(ReviewedIngredients.problem(release("PUBLISHED", 0), "attribute-1", "batch-1")).isNull();
        assertThat(ReviewedIngredients.problem(release("REVOKED", 0), "attribute-1", "batch-1")).contains("REVOKED");
        assertThat(ReviewedIngredients.problem(release("PUBLISHED", 0), "attribute-2", "batch-1")).contains("버전");
        assertThat(ReviewedIngredients.problem(release("PUBLISHED", 0), "attribute-1", "batch-2")).contains("버전");
    }
}
