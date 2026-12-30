package com.yorijori.preference.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.yorijori.preference.config.OnboardingProperties;
import com.yorijori.preference.config.RankingProperties;
import com.yorijori.preference.repository.CatalogReplicaRepository.Applied;
import com.yorijori.preference.repository.CombinationContextRepository;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.service.FoodMapping.Mode;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class FoodMappingTest {
    @TempDir Path dir;
    private final JsonMapper json = new JsonMapper();
    private final OnboardingCatalog catalog = new OnboardingCatalog(new OnboardingProperties(List.of(), null));
    private final HomeRepository home = mock(HomeRepository.class);
    private final ProfileService.Safety safe = new ProfileService.Safety(true, Set.of(), Set.of(), Set.of());
    private final List<String> favorites = List.of("BUNSIK");
    private final ObjectNode file = (ObjectNode) json.readTree("""
            {"schemaVersion":"1","catalogVersion":"v","dictionaryVersion":"d","mappingVersion":"foods-1",
             "entries":[{"productId":"02","productVersion":"3","productTypeId":"8110",
                         "requiredAttributeIds":["8110"],"foodIds":["BUNSIK","KOREAN"]}]}
            """);

    private FoodMapping mapping(Mode mode) throws IOException {
        byte[] bytes = json.writeValueAsBytes(file);
        Path path = Files.write(dir.resolve("foods.json"), bytes);
        return new FoodMapping(mode, path.toString(), CatalogVerifier.sha256(bytes), catalog);
    }

    private ObjectNode item(String id) {
        var item = json.createObjectNode().put("productId",id).put("productVersion","3")
                .put("productTypeId","8110").put("homeCategoryId","home").put("subcategoryId",id)
                .put("recommendable",true).put("saleStatus","ON_SALE").put("safetyMetadataVersion","s")
                .put("safetyInfoStatus","COMPLETE").put("ingredientInfoStatus","COMPLETE");
        item.putArray("attributeIds").add("8110");
        item.putArray("ingredientIds").add("rice-"+id);
        item.putArray("allergenIds").add("milk-"+id);
        return item;
    }

    private CatalogIndex.View view(ObjectNode second) {
        var first = item("01");
        return new CatalogIndex.View(new Applied("v","hash","d"), Map.of(),
                Map.of("01",first,"02",second),List.of(first,second), Map.of());
    }

    private PersonalPlanner planner(Mode mode, Map<String,List<String>> legacy) throws IOException {
        var swipe = mock(SwipeService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(swipe,"dictionary","d");
        ReflectionTestUtils.setField(swipe,"metadata","s");
        var settings = new RankingProperties("d","legacy",legacy,null,null);
        var activity = mock(CombinationContextRepository.class);
        when(activity.signals(any(), anyLong(), any()))
                .thenReturn(new CombinationContextRepository.Signals(List.of(), Map.of()));
        return new PersonalPlanner(home, activity, swipe, settings, mapping(mode), json);
    }

    private HomeSupply.Query query(long epoch, long position) {
        return new HomeSupply.Query("u","session",epoch,1,1,1,"PERSONAL",null,null,null,null,1,
                position,List.of(),false);
    }

    private void state(long epoch, long likes, boolean unlocked) {
        when(home.state("u")).thenReturn(new HomeRepository.State("u",epoch,1,1,1,likes,unlocked,false));
    }

    @Test void allSelectionsIncludingEmptyAndDuplicates() throws IOException {
        var foods = catalog.options().foodCards();
        assertEquals(6,foods.size());
        var view = view(item("02"));
        for (var target : foods) {
            ((ObjectNode) file.at("/entries/0")).putArray("foodIds").add(target.foodId());
            var mapping = mapping(Mode.ACTIVE);
            for (int mask=0; mask<64; mask++) {
                var selected = new ArrayList<String>();
                for (int i=0; i<6; i++) if ((mask & (1<<i))!=0) selected.add(foods.get(i).foodId());
                double expected = selected.contains(target.foodId()) ? 0.25 : 0;
                Collections.reverse(selected);
                selected.addAll(List.copyOf(selected));
                var scoring = mapping.scoring(view,selected,10);
                assertEquals(expected,scoring.dynamic("02"));
                assertEquals(0,scoring.dynamic("01"));
            }
        }
    }

    @Test void plannerAppliesOnceAndReReadsLikeCountAfterUndoAndReset() throws IOException {
        var planner = planner(Mode.ACTIVE,Map.of("BUNSIK",List.of("8110")));
        var view = view(item("02"));
        for (long likes : new long[]{10,30,100,99}) {
            state(1,likes,true);
            var chosen = planner.plan(query(1,0),view,safe,List.of("KOREAN","BUNSIK")).orElseThrow().get("02");
            assertNotNull(chosen);
            assertEquals(2.5/likes,chosen.get("onboarding").asDouble(),1e-12);
            assertEquals(1.25/likes,chosen.get("score").asDouble(),1e-12);
            assertEquals(likes,chosen.get("onboardingLikes").asLong());
            assertEquals("foods-1",chosen.get("mappingVersion").asString());
            assertEquals("NONE",chosen.get("reasonType").asString());
            assertEquals(0,chosen.get("behavior").asDouble());
        }
        state(2,0,false);
        assertTrue(planner.plan(query(2,0),view,safe,favorites).isEmpty());
        state(2,10,true);
        assertTrue(planner.plan(query(1,0),view,safe,favorites).isEmpty());
        assertEquals(.125,planner.plan(query(2,0),view,safe,favorites).orElseThrow().get("02").get("score").asDouble());
    }

    @Test void offAndObservePreserveLegacyRankingAndEvidence() throws IOException {
        state(1,10,true);
        var view = view(item("02"));
        for (boolean legacy : List.of(false,true)) {
            Map<String,List<String>> rules = legacy ? Map.of("BUNSIK",List.of("8110")) : Map.of();
            var baseline = planner(Mode.OFF,rules).plan(query(1,0),view,safe,favorites).orElseThrow();
            assertEquals(legacy ? 1.0 : 0, baseline.get("01").get("onboarding").asDouble());
            assertEquals(baseline,planner(Mode.OBSERVE,rules).plan(query(1,0),view,safe,favorites).orElseThrow());
        }
    }

    @Test void safetyAndPopularityTakePrecedence() throws IOException {
        state(1,10,true);
        var planner = planner(Mode.ACTIVE,Map.of());
        var view = view(item("02"));
        for (var blocked : List.of(new ProfileService.Safety(true,Set.of("milk-02"),Set.of(),Set.of()),
                new ProfileService.Safety(true,Set.of(),Set.of("rice-02"),Set.of()),
                new ProfileService.Safety(true,Set.of(),Set.of(),Set.of("02")))) {
            assertTrue(planner.plan(query(1,0),view,blocked,favorites).orElseThrow().containsKey("01"));
        }
        var unverified = view(item("02").put("safetyInfoStatus","INCOMPLETE"));
        var allergic = new ProfileService.Safety(true,Set.of("egg"),Set.of(),Set.of());
        assertTrue(planner.plan(query(1,0),unverified,allergic,favorites).orElseThrow().containsKey("01"));
        assertTrue(planner.plan(query(1,0),unverified,safe,favorites).orElseThrow().containsKey("02"));
        for (var invalid : List.of(item("02").putNull("subcategoryId"), item("02").put("saleStatus","SOLD_OUT"))) {
            assertTrue(planner.plan(query(1,0),view(invalid),safe,favorites).orElseThrow().containsKey("01"));
        }
        for (int position : List.of(3,6,9)) {
            var pick = planner.plan(query(1,position),view,safe,favorites).orElseThrow().get("01");
            assertEquals("POPULAR_RANK",pick.get("selectionReason").asString());
        }
    }

    @Test void rejectsStaleOrPartialVersions() throws IOException {
        var active = mapping(Mode.ACTIVE);
        assertEquals(.25,active.scoring(view(item("02")),favorites,10).dynamic("02"));
        for (var item : List.of(item("02").put("productVersion","4"), item("02").put("productTypeId","x"),
                item("02").putNull("attributeIds"))) {
            assertNull(active.scoring(view(item),favorites,10).version());
        }
        for (String field : List.of("catalogVersion","dictionaryVersion","schemaVersion","mappingVersion")) {
            var original = file.get(field);
            file.put(field,field.equals("mappingVersion") ? "" : "other");
            assertNull(mapping(Mode.ACTIVE).scoring(view(item("02")),favorites,10).version());
            file.set(field,original);
        }
    }

    @Test void malformedMappingDoesNotBreakHomeOrReenableLegacyBonus() throws IOException {
        var view = view(item("02"));
        var entry = (ObjectNode)file.at("/entries/0");
        file.putArray("entries").add(entry).add(entry);
        state(1,10,true);
        var pick = planner(Mode.ACTIVE,Map.of("BUNSIK",List.of("8110")))
                .plan(query(1,0),view,safe,favorites).orElseThrow().get("01");
        assertEquals(0,pick.get("score").asDouble());
        assertFalse(pick.has("mappingVersion"));
        file.putArray("entries").add(entry);
        entry.putArray("foodIds").add("HOME_PARTY");
        assertNull(mapping(Mode.ACTIVE).scoring(view,favorites,10).version());
        entry.putArray("foodIds").add("PARTY");
        entry.remove("productVersion");
        assertNull(mapping(Mode.ACTIVE).scoring(view,favorites,10).version());
        assertNull(new FoodMapping(Mode.ACTIVE,dir.resolve("foods.json").toString(),"bad",catalog)
                .scoring(view,favorites,10).version());
    }
}
