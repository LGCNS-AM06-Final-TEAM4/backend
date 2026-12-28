package com.yorijori.preference.service;

import static com.yorijori.preference.service.PersonalRanking.*;
import static com.yorijori.preference.service.PersonalSelection.*;
import static org.junit.jupiter.api.Assertions.*;

import com.yorijori.preference.repository.CombinationContextRepository.Signal;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class PersonalRankingTest {
    private static final Category A = new Category("home", "a");
    private static final Category B = new Category("home", "b");
    private static final Category C = new Category("other", "c");

    private static Signal signal(String product, String type, String attrs, int amount) {
        return new Signal(LocalDate.of(2026, 12, 28), product, type, UUID.randomUUID().toString(),
                attrs, "d1", "v1", BigDecimal.valueOf(amount), BigDecimal.valueOf(amount), "food", "tea");
    }

    private static PersonalRanking ranking(Signal... events) {
        return new PersonalRanking(new ContextActivity(List.of(events), new HashSet<>(), new JsonMapper()));
    }

    private static Product product(String id, Category category, double onboarding) {
        return new Product(id, category, List.of(), "food", "tea", 100L, onboarding);
    }

    @Test
    void combinesCommittedWeightsInclusivePriceCdfAndMaximumJaccard() {
        var engine = ranking(signal("like", "LIKE", "[\"a\"]", 1),
                signal("x", "PRICE_DISLIKE", "[]", 100),
                signal("y", "PRICE_DISLIKE", "[]", 100),
                signal("z", "PRICE_DISLIKE", "[]", 200),
                signal("m", "GENERAL_MODAL", "[\"a\",\"b\",\"c\"]", 1),
                signal("n", "GENERAL_MODAL", "[\"a\",\"b\",\"c\"]", 1),
                signal("o", "GENERAL_MODAL", "[]", 1));
        var s = engine.score(new Product("p", A, List.of("a","b","d"), "food","tea",100L,0.8));
        assertEquals(0.5 / 3, s.behavior());
        assertEquals(2.0 / 3, s.pricePenalty());
        assertEquals(0.5, s.modalSimilarity());
        assertEquals(0.4 + 0.25 / 3 - 0.2 - 0.15, s.total(), 1e-12);
        assertEquals(0, engine.score(new Product("p", A, List.of(), "food","other",100L,0)).total());
        assertThrows(IllegalArgumentException.class,
                () -> engine.score(new Product("p", A, List.of(), "food","tea",null,0)));
    }

    @Test
    void strongestPositiveUsesOriginalIdAndReviewedTextOnly() {
        var rank = ranking(signal("like","LIKE","[\"2\",\"10\"]",1));
        var p = new Product("p", A, List.of("2","10","other"), "food","tea",100L,0);
        var best = rank.strongest(p).orElseThrow();
        assertEquals("10",best.attributeId());
        assertEquals(0.5 * (0.5 / 1.5) / 3, best.value());
        assertTrue(ranking().strongest(p).isEmpty());
        var config = new com.yorijori.preference.config.RankingProperties(
                "d1","map1",Map.of("food",List.of("10")),"t1",Map.of("2","검수 문구"));
        assertNull(config.message("d1",best.attributeId()));
        assertNull(config.message("d2","2"));
        assertEquals(Set.of("10"),config.mapped("d1",List.of("food")));
        assertTrue(config.mapped("d2",List.of("food")).isEmpty());
    }

    @Test
    void sameProductWithEmptyAttributesHasFullPenaltyWithoutClamping() {
        var engine = ranking(signal("p", "PRICE_DISLIKE", "[]", 50),
                signal("p", "GENERAL_MODAL", "[]", 1));
        var s = engine.score(product("p", A, 0));
        assertEquals(-0.6, s.total());
        assertEquals(-60000000L, s.rankKey());
    }

    @Test
    void sortsByRoundedKeyThenIdAndRejectsDuplicates() {
        var p = product("01", A, 0);
        var ranked = ranking().rank(List.of(product("2", B, 1e-9), p, product("9", C, 1)));
        assertEquals(List.of("9","01","2"), ranked.stream().map(r -> r.product().id()).toList());
        assertThrows(IllegalArgumentException.class, () -> ranking().rank(List.of(p, p)));
    }

    private static PersonalSelection selection(List<String> popular, Product... items) {
        return new PersonalSelection("v", ranking().rank(List.of(items)), "v", popular, false);
    }

    @Test
    void repeatsSlotsAndIntersectsPopularOrderWithEligibleProducts() {
        var plan = selection(List.of("unsafe","2","1"), product("1", A, 1), product("2", C, 0));
        for (int i = 1; i <= 20; i++) {
            var pick = assertInstanceOf(Pick.class, plan.select(i, List.of(), Set.of()));
            boolean explore = Set.of(4,7,10,14,17,20).contains(i);
            assertEquals(explore ? "2" : "1", pick.candidate().product().id());
            assertEquals(explore ? Slot.EXPLORE : Slot.PERSONAL, pick.actual());
            assertEquals(pick.requested(), pick.actual());
        }
        var pick = (Pick) plan.select(4, List.of(B), Set.of());
        assertEquals("2", pick.candidate().product().id());
        assertEquals(0, pick.level());
    }

    @Test
    void cumulativeRelaxationUsesLastNineAndRestartsForEverySlot() {
        var plan = selection(List.of("1"), product("1", A, 1));
        assertEquals(1, ((Pick) plan.select(4, List.of(B), Set.of())).level());
        assertEquals(2, ((Pick) plan.select(5, List.of(B,B,B,B), Set.of())).level());
        assertEquals(3, ((Pick) plan.select(6, List.of(A,B,A,B), Set.of())).level());
        assertEquals(4, ((Pick) plan.select(7, List.of(A), Set.of())).level());
        assertEquals(0, ((Pick) plan.select(11, List.of(A,A,C,C,C,C,C,C,C,B), Set.of())).level());
        assertEquals(Stop.EXHAUSTED, plan.select(7, List.of(A), Set.of("1")));
    }

    @Test
    void strictCandidateBeatsHigherRankAndOnlyEmptyPopularPoolFallsBack() {
        var plan = selection(List.of("1","2"), product("1", A, 1), product("2", C, 0.5), product("3", B, 0));
        assertEquals("2", ((Pick) plan.select(4, List.of(B), Set.of())).candidate().product().id());
        var relaxed = (Pick) plan.select(4, List.of(A), Set.of("2"));
        assertEquals(4, relaxed.level());
        assertEquals(Reason.POPULAR_RANK, relaxed.reason());
        var fallback = (Pick) plan.select(4, List.of(A), Set.of("1","2"));
        assertEquals(Reason.PERSONALIZED_FALLBACK, fallback.reason());
        assertEquals(Slot.EXPLORE, fallback.requested());
        assertEquals(Slot.PERSONAL, fallback.actual());
        assertEquals(0, fallback.level());
    }

    @Test
    void matchesLevelByLevelSearchAcrossSeededHistories() {
        var random = new Random(511);
        var categories = List.of(A, B, C, new Category("other", "d"));
        var ids = List.of("1","2","3","4");
        var plan = selection(ids, product("1", A, 1), product("2", B, 0.8),
                product("3", C, 0.6), product("4", categories.get(3), 0.4));
        for (int trial = 0; trial < 600; trial++) {
            var recent = random.ints(random.nextInt(10), 0, 4).mapToObj(categories::get).toList();
            var excluded = new HashSet<String>();
            for (String id : ids) if (random.nextBoolean()) excluded.add(id);
            boolean explore = random.nextBoolean();
            var result = plan.select(explore ? 14 : 15, recent, excluded);
            var last = recent.isEmpty() ? null : recent.get(recent.size() - 1);
            String expected = null;
            int step = 0;
            search:
            for (; step <= 4; step++) {
                for (int i = 0; i < ids.size(); i++) {
                    if (excluded.contains(ids.get(i))) continue;
                    var c = categories.get(i);
                    if (step == 0 && explore && last != null && last.home().equals(c.home())) continue;
                    if (step < 2 && recent.stream().filter(x -> x.home().equals(c.home())).count() >= 4) continue;
                    if (step < 3 && recent.stream().filter(x -> x.subcategory().equals(c.subcategory())).count() >= 2) continue;
                    if (step < 4 && last != null && last.subcategory().equals(c.subcategory())) continue;
                    expected = ids.get(i);
                    break search;
                }
            }
            if (expected == null) assertEquals(Stop.EXHAUSTED, result);
            else {
                var pick = assertInstanceOf(Pick.class, result);
                assertEquals(expected, pick.candidate().product().id());
                assertEquals(step, pick.level());
            }
        }
    }

    @Test
    void missingMetadataOrIncompatibleVersionsNeverProveExhaustion() {
        var missing = selection(List.of("x"), product("x", new Category("home", null), 1));
        assertEquals(Stop.DATA_NOT_READY, missing.select(4, List.of(), Set.of()));
        assertEquals(Stop.DATA_NOT_READY, new PersonalSelection("v", List.of(), "v", null, false)
                .select(1, List.of(), Set.of()));
        assertEquals(Stop.RETRY, new PersonalSelection("v", List.of(), "old", List.of(), false)
                .select(1, List.of(), Set.of()));
        assertEquals(Stop.DATA_NOT_READY, new PersonalSelection("v", List.of(), "v", List.of(), true)
                .select(1, List.of(), Set.of()));
        assertEquals(Stop.EXHAUSTED, selection(List.of()).select(4, List.of(), Set.of()));
    }
}
