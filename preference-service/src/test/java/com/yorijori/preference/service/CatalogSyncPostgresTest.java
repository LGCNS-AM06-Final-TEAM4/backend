package com.yorijori.preference.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.preference.exception.SwipeErrorCode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.yorijori.preference.client.CatalogReader;
import com.yorijori.preference.client.CatalogSnapshotApi;
import com.yorijori.preference.config.RankingProperties;
import com.yorijori.preference.repository.CombinationContextRepository;
import com.yorijori.preference.repository.ProfileRepository;
import com.yorijori.preference.dto.HomeCommand;
import com.yorijori.preference.dto.SwipeCommand;
import com.yorijori.preference.dto.WishCommand;
import com.yorijori.preference.dto.OnboardingRequest;
import com.yorijori.preference.dto.ProfilePatch;
import com.yorijori.preference.dto.ResetRequest;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.repository.SwipeRepository;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(properties={"spring.cloud.config.enabled=false","eureka.client.enabled=false",
        "spring.data.redis.password=test-only","management.health.redis.enabled=false","INTERNAL_API_KEY=test-only",
        "preference.snapshot.enabled=true","preference.snapshot.initial-delay-ms=3600000",
        "preference.ranking.dictionary-version=d1","preference.ranking.template-version=t1",
        "preference.ranking.messages[11]=달콤한 맛을 좋아하셔서 추천해요.",
        "preference.home.approved-dictionary=d1","preference.home.approved-safety-metadata=v1"})
@Testcontainers(disabledWithoutDocker=true)
@Tag("postgres")
class CatalogSyncPostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema","preference");
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @Autowired CatalogReplicaRepository replicas;
    @Autowired IngredientRemapService ingredients;
    @Autowired CatalogReader reader;
    @Autowired HomeRepository home;
    @Autowired SwipeRepository swipes;
    @Autowired HomeService homeService;
    @Autowired SwipeService swipe;
    @Autowired ResetService resets;
    @Autowired RecommendationQueue queue;
    @Autowired WishService wishes;
    @Autowired ProfileService profiles;
    @MockitoBean CatalogSnapshotApi api;
    @TempDir Path temp;
    private CatalogSync sync;
    @Autowired CatalogIndex index;
    @Autowired HomeSupply supply;
    private CatalogVerifier verifier;
    private ObjectNode first;
    private ObjectNode second;
    private ObjectNode copy;
    private ObjectNode item;
    private String hash;
    private Runnable duringDisplay = () -> {};

    @AfterEach
    void awaitCommittedRefreshes() {
        // 다음 테스트의 TRUNCATE와 이전 테스트의 커밋 후 조회가 겹치지 않게 한다.
        org.awaitility.Awaitility.await().atMost(10,TimeUnit.SECONDS).until(queue::idle);
    }

    @BeforeEach
    void prepare() throws Exception {
        db.execute("TRUNCATE preference.product_attribute_snapshot,preference.attribute_definition_snapshot,"
                +"preference.product_snapshot,preference.catalog_replica_state,preference.user_constraint CASCADE");
        db.update("INSERT INTO preference.user_preference(user_id) VALUES ('u') ON CONFLICT DO NOTHING");
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                    allergy_selection_status,completed_at) VALUES ('u','v1','[]','[]','NONE',now()) ON CONFLICT DO NOTHING
                """);
        Path path=Files.writeString(temp.resolve("attrs.json"),
                """
                [{"id":11,"scope":"food","kind":"taste","value":"sweet","match_eligible":true}]
                """);
        String digest=CatalogVerifier.sha256(Files.readAllBytes(path));
        verifier=new CatalogVerifier(json,"d1","v1",path.toString(),digest);
        index.publish(null);
        sync=new CatalogSync(reader,verifier,replicas,index,ingredients,json);
        item=(ObjectNode)json.readTree("""
                {"productId":"001","productVersion":"3","recommendable":true,"saleStatus":"ON_SALE",
                 "categoryId":"meat_egg","homeCategoryId":"meat_egg","categoryName":"고기·달걀","subcategoryId":null,
                 "departmentId":"34","productTypeId":null,"price":{"amount":900,"currency":"KRW"},
                 "attributeIds":["11"],"popularityScore":100.0,"safetyMetadataVersion":"v1","safetyInfoStatus":"COMPLETE",
                 "ingredientInfoStatus":"INCOMPLETE","ingredientIds":[],"allergenIds":["MILK","EGG"],
                 "allergens":[{"allergenCode":"MILK","relationType":"CONTAINS","verificationStatus":"VERIFIED"},
                              {"allergenCode":"EGG","relationType":"MAY_CONTAIN","verificationStatus":"VERIFIED"}]}
                """);
        var other=item.deepCopy().put("productId","2");
        hash=CatalogVerifier.sha256(new org.erdtman.jcs.JsonCanonicalizer(
                json.writeValueAsString(List.of(item,other))).getEncodedUTF8());
        first=json.createObjectNode().put("status","AVAILABLE").put("catalogVersion","rec-a").put("nextCursor","next");
        first.putObject("manifest").put("dictionaryVersion","d1").put("dictionaryContentSha256",digest)
                .put("mappingVersion","home-category-v1.0").put("popularityVersion","raw").put("itemCount",2).put("manifestHash",hash)
                .put("ingredientReleaseVersion","ingredient-"+"1".repeat(64));
        first.putArray("items").add(item);
        second=first.deepCopy().putNull("nextCursor");
        second.putArray("items").add(other);
        copy=(ObjectNode)json.readTree("""
                {"productId":"001","name":"고기","price":1000,"discountPrice":900,"soldOut":false,"saleStatus":"ON_SALE",
                 "catalogVersion":"raw","sourceRevision":"3","deletedAt":null,"reviewCount":8,"rating":4,"ingredients":[]}
                """);
        var copies=json.createObjectNode().put("hasNext",false);
        copies.putArray("items").add(copy).add(copy.deepCopy().put("productId","2"));
        when(api.copies("test-only",Map.of("size","500"))).thenReturn(ApiResponse.ok(copies));
        when(api.snapshot("test-only",Map.of("size","500"))).thenReturn(ApiResponse.ok(first));
        when(api.snapshot("test-only",Map.of("cursor","next"))).thenReturn(ApiResponse.ok(second));
        when(api.snapshot("test-only",Map.of("knownVersion","rec-a","knownManifestHash",hash)))
                .thenReturn(ApiResponse.ok(json.createObjectNode().put("status","UNCHANGED")
                        .put("catalogVersion","rec-a").put("manifestHash",hash)));
        when(api.display(eq("test-only"),any())).thenAnswer(invocation->{
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive()).isFalse();
            duringDisplay.run();
            var response=json.createObjectNode();
            response.putArray("missingProductIds");
            var rows=response.putArray("items");
            for (String id:invocation.<CatalogSnapshotApi.DisplayRequest>getArgument(1).productIds()) {
                rows.addObject().put("productId",id).put("productVersion","3").put("name","고기")
                        .put("saleStatus","ON_SALE").put("imageVersion","img").put("imageUrl","img.jpg")
                        .putObject("price").put("currency","KRW").put("amount",900);
            }
            return ApiResponse.ok(response);
        });
    }

    private void sixProducts() throws Exception {
        var items = new ArrayList<ObjectNode>();
        var copies = json.createObjectNode().put("hasNext",false);
        var rows = copies.putArray("items");
        for (int i=1;i<=6;i++) {
            String id = Integer.toString(i);
            items.add(item.deepCopy().put("productId",id).put("subcategoryId","sub"+id));
            var product = items.get(i-1).put("ingredientInfoStatus","COMPLETE");
            var details = copy.deepCopy().put("productId",id);
            if (i==1 || i==3 || i==5) {
                product.putArray("ingredientIds").add("egg");
                details.putArray("ingredients").addObject().put("semanticId","egg").put("name","달걀");
            }
            rows.add(details);
        }
        hash=CatalogVerifier.sha256(new org.erdtman.jcs.JsonCanonicalizer(json.writeValueAsString(items)).getEncodedUTF8());
        first.putNull("nextCursor").set("items",json.valueToTree(items));
        ((ObjectNode)first.get("manifest")).put("manifestHash",hash).put("itemCount",6);
        when(api.copies("test-only",Map.of("size","500"))).thenReturn(ApiResponse.ok(copies));
        when(api.snapshot("test-only",Map.of("knownVersion","rec-a","knownManifestHash",hash)))
                .thenReturn(ApiResponse.ok(json.createObjectNode().put("status","UNCHANGED")
                        .put("catalogVersion","rec-a").put("manifestHash",hash)));
        sync.refresh();
        assertThat(index.current().personal()).hasSize(6);
    }

    @Test
    void delayedPersonalPageCannotOverwriteNewerPublication() throws Exception {
        sixProducts();
        String user = unlockedUser();
        var opened = homeService.command(user,"SCOPE",new HomeCommand.Scope(UUID.randomUUID().toString(),
                null,null,null,null,"PERSONAL",null,"CARD",null,null,null,null));
        String session = opened.get("sessionId").asString();
        String generation = opened.get("scopeGeneration").asString();
        var request = new HomeCommand.Cards(session,generation,opened.get("nextCursor").asString(),2);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var once = new java.util.concurrent.atomic.AtomicBoolean();
        duringDisplay = () -> {
            if (once.compareAndSet(false,true)) {
                entered.countDown();
                try { assertThat(resume.await(10,TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            }
        };
        var old = CompletableFuture.supplyAsync(() -> homeService.cards(user,request));
        try {
            assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
            db.update("UPDATE preference.user_preference SET authority_revision=authority_revision+1 WHERE user_id=?",user);
            home.invalidateTail(user,true);
            homeService.refresh(user);
        } finally {
            resume.countDown();
        }
        var page = old.get(10,TimeUnit.SECONDS);
        assertThat(page.at("/cards/0/productId").asString()).isEqualTo("3");
        assertThat(page.at("/cards/1/requestedSlotType").asString()).isEqualTo("EXPLORE");
        assertThat(page.get("authorityRevision").asString()).isEqualTo("2");
        var recovered = homeService.cards(user,new HomeCommand.Cards(session,generation,null,null));
        assertThat(recovered.at("/cards/0")).isEqualTo(opened.at("/cards/0"));
        assertThat(recovered.at("/cards/1")).isEqualTo(opened.at("/cards/1"));
        assertThat(recovered.path("cards").size()).isEqualTo(6);
        assertThat(home.seen(user,0,session)).isEmpty();
        assertThat(db.queryForObject("SELECT count(*) FROM preference.recommendation_snapshot WHERE session_id=?",
                Integer.class,session)).isEqualTo(2);
    }

    @Test
    void confirmedSwipePublishesAfterCommitAndPreservesTwoProtectedTokens() throws Exception {
        sixProducts();
        String user=unlockedUser();
        var opened = homeService.command(user,"SCOPE",new HomeCommand.Scope(UUID.randomUUID().toString(),
                null,null,null,null,"PERSONAL",null,"CARD",null,null,null,null));
        String session=opened.get("sessionId").asString();
        String generation=opened.get("scopeGeneration").asString();
        String epoch=opened.get("epoch").asString();
        var page=homeService.cards(user,new HomeCommand.Cards(session,generation,opened.get("nextCursor").asString(),2));
        for (int i=0;i<2;i++) {
            var card=opened.get("cards").get(i);
            String token=card.get("cardToken").asString();
            homeService.command(user,"IMPRESSION",new HomeCommand.Impression(UUID.randomUUID().toString(),
                    session,generation,epoch,token,"2026-12-28T01:00:00Z"));
            swipe.execute(user,SwipeCommand.Operation.SWIPE,new SwipeCommand(UUID.randomUUID().toString(),
                    session,generation,epoch,Integer.toString(i+1),token,card.get("productId").asString(),
                    SwipeCommand.Direction.RIGHT,SwipeCommand.SlotType.PERSONAL,null,null,null,null));
        }
        org.awaitility.Awaitility.await().atMost(10,TimeUnit.SECONDS).until(() ->
                db.queryForObject("SELECT count(*) FROM preference.recommendation_snapshot WHERE session_id=? AND authority_revision=3",
                        Integer.class,session)==1);
        var after=homeService.cards(user,new HomeCommand.Cards(session,generation,null,null));
        assertThat(after.at("/cards/0")).isEqualTo(page.at("/cards/0"));
        assertThat(after.at("/cards/1")).isEqualTo(page.at("/cards/1"));
        assertThat(after.get("cards").size()).isEqualTo(4);
        assertThat(home.seen(user,0,session)).hasSize(2);
    }

    @Test
    void returningFromListContinuesAfterAnchorWithoutWrapping() throws Exception {
        sixProducts();
        String user=unlockedUser();
        var list=homeService.command(user,"SCOPE",new HomeCommand.Scope(UUID.randomUUID().toString(),
                null,null,null,null,"POPULAR",null,"LIST",null,null,null,null));
        String session=list.get("sessionId").asString();
        String generation=list.get("scopeGeneration").asString();
        var returned=homeService.command(user,"SCOPE",new HomeCommand.Scope(UUID.randomUUID().toString(),
                session,generation,list.get("epoch").asString(),list.get("authorityRevision").asString(),
                "POPULAR",null,"CARD","3",list.get("snapshotVersion").asString(),null,null));
        assertThat(returned.at("/cards/0/productId").asString()).isEqualTo("3");
        var page=homeService.cards(user,new HomeCommand.Cards(session,generation,returned.get("nextCursor").asString(),10));
        assertThat(page.path("cards").size()).isEqualTo(2);
        assertThat(page.at("/cards/0/productId").asString()).isEqualTo("5");
        assertThat(page.at("/cards/1/productId").asString()).isEqualTo("6");
        var end=homeService.cards(user,new HomeCommand.Cards(session,generation,page.get("nextCursor").asString(),10));
        assertThat(end.get("exhausted").asBoolean()).isTrue();
    }

    private class Deck {
        final String user=unlockedUser();
        final String session, generation, epoch;
        final List<JsonNode> cards=new ArrayList<>();

        Deck(String mode) {
            var opened=homeService.command(user,"SCOPE",new HomeCommand.Scope(UUID.randomUUID().toString(),
                    null,null,null,null,mode,null,"CARD",null,null,null,null));
            session=opened.get("sessionId").asString();
            generation=opened.get("scopeGeneration").asString();
            epoch=opened.get("epoch").asString();
            opened.get("cards").forEach(cards::add);
            read(opened.get("nextCursor").asString()).get("cards").forEach(cards::add);
            assertThat(cards).hasSize(6);
        }

        JsonNode read(String cursor) {
            return homeService.cards(user,new HomeCommand.Cards(session,generation,cursor,null));
        }

        void show(int i) {
            homeService.command(user,"IMPRESSION",new HomeCommand.Impression(UUID.randomUUID().toString(),
                    session,generation,epoch,cards.get(i).get("cardToken").asString(),"2026-12-28T01:00:00Z"));
        }

        JsonNode move(int i, boolean exclude) {
            var card=cards.get(i);
            return swipe.execute(user,exclude ? SwipeCommand.Operation.FEEDBACK : SwipeCommand.Operation.SWIPE,
                    new SwipeCommand(UUID.randomUUID().toString(),session,generation,epoch,
                            Long.toString(home.state(user).revision()),card.get("cardToken").asString(),
                            card.get("productId").asString(),exclude ? null : SwipeCommand.Direction.RIGHT,
                            exclude ? null : SwipeCommand.SlotType.valueOf(card.get("slotType").asString()),
                            exclude ? SwipeCommand.Reason.CANNOT_EAT : null,exclude ? List.of("egg") : null,null,null)).body();
        }
    }

    @ParameterizedTest
    @ValueSource(strings={"POPULAR","PERSONAL"})
    void invalidatedMutableDoesNotBlockSafeReplacement(String mode) throws Exception {
        sixProducts();
        var deck=new Deck(mode);
        deck.show(0);
        deck.move(0,true);
        assertThat(db.queryForObject("SELECT slot_state FROM preference.swipe_slot WHERE session_id=? AND slot_no=3",
                String.class,deck.session)).isEqualTo("INVALIDATED");
        var recovered=deck.read(null);
        assertThat(recovered.at("/cards/0/cardToken")).isEqualTo(deck.cards.get(1).get("cardToken"));
        assertThat(recovered.at("/cards/1/productId").asString()).isEqualTo("4");
        assertThat(recovered.at("/cards/2/productId").asString()).isEqualTo("6");
        assertThat(recovered.get("cards").size()).isEqualTo(3);
    }

    private void unverifiedAllergens() {
        item.put("safetyInfoStatus","INCOMPLETE").putArray("allergenIds");
        item.putArray("allergens");
    }

    @ParameterizedTest
    @ValueSource(strings={"POPULAR","PERSONAL"})
    void unverifiedAllergenProductsAreShownAndSwipedOnlyWithoutAllergy(String mode) throws Exception {
        unverifiedAllergens();
        sixProducts();
        var deck=new Deck(mode);
        deck.show(0);
        assertThat(deck.move(0,false).get("pendingActionId").asString()).isNotBlank();
        deck.show(1);

        // 알레르기를 등록하면 확인되지 않은 예약 카드를 바로 막고 새 카드로도 내지 않는다.
        long version=db.queryForObject("SELECT revision FROM preference.onboarding WHERE user_id=?",Long.class,deck.user);
        profiles.patch(deck.user,UUID.randomUUID(),version,new ProfilePatch("THREE_FOUR","WEEKLY_3_5",
                new OnboardingRequest.Allergy(false,List.of("EGG"),List.of()),null));
        assertThat(db.queryForList("SELECT DISTINCT slot_state FROM preference.swipe_slot WHERE session_id=? AND exposed_at IS NULL",
                String.class,deck.session)).containsExactly("INVALIDATED");
        assertThatThrownBy(() -> homeService.command(deck.user,"SCOPE",new HomeCommand.Scope(UUID.randomUUID().toString(),
                null,null,null,null,mode,null,"CARD",null,null,null,null))).isInstanceOf(BusinessException.class);
    }

    @Test
    void excludingIngredientKeepsUnverifiedCardsWithoutAllergy() throws Exception {
        unverifiedAllergens();
        sixProducts();
        var deck=new Deck("POPULAR");
        deck.show(0);
        // 못 먹어요로 예약 카드를 다시 심사해도 알레르기가 없으면 미확인 상품을 남긴다.
        deck.move(0,true);
        assertThat(db.queryForList("""
                SELECT product_id FROM preference.swipe_slot
                 WHERE session_id=? AND exposed_at IS NULL AND slot_state<>'INVALIDATED' ORDER BY slot_no
                """,String.class,deck.session)).containsExactly("2","4","6");
    }

    @Test
    void readyCardsSurviveDisplayFailureAndSummaryWaitsForLastExposure() throws Exception {
        sixProducts();
        var deck=new Deck("PERSONAL");
        duringDisplay=() -> { throw new IllegalStateException("I06 offline"); };
        for (int i=0;i<5;i++) {
            deck.show(i);
            deck.move(i,false);
        }
        org.awaitility.Awaitility.await().atMost(5,TimeUnit.SECONDS).until(() ->
                swipes.active(deck.user).orElseThrow().nav().path("tailExhausted").asBoolean(false));
        assertThatThrownBy(() -> homeService.summary(deck.user)).isInstanceOf(BusinessException.class);
        deck.show(5);
        assertThatThrownBy(() -> deck.move(5,false)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(SwipeErrorCode.NO_NEXT_CARD));
        assertThat(deck.read(deck.read(null).get("nextCursor").asString()).get("exhausted").asBoolean()).isTrue();
        assertThat(homeService.summary(deck.user).get("viewedCount").asInt()).isEqualTo(6);
    }

    @Test
    void summaryRequiresLastExposureAndSurvivesResume() throws Exception {
        sixProducts();
        var deck=new Deck("PERSONAL");
        for (int i=0;i<5;i++) {
            deck.show(i);
            deck.move(i,false);
            if (i>0) {
                org.awaitility.Awaitility.await().atMost(5,TimeUnit.SECONDS).until(() ->
                        !swipes.active(deck.user).orElseThrow().nav().path("refreshTail").asBoolean(false));
                deck.read(null).get("cards").forEach(card ->
                        deck.cards.set(Integer.parseInt(card.get("productId").asString())-1,card));
            }
        }
        assertThatThrownBy(() -> homeService.summary(deck.user)).isInstanceOf(BusinessException.class);
        deck.show(5);
        assertThat(deck.read(deck.read(null).get("nextCursor").asString()).get("exhausted").asBoolean()).isTrue();
        assertThat(homeService.summary(deck.user).get("viewedCount").asInt()).isEqualTo(6);
        homeService.command(deck.user,"SCOPE",new HomeCommand.Scope(UUID.randomUUID().toString(),
                deck.session,deck.generation,deck.epoch,"6","PERSONAL",null,"CARD",null,null,null,null));
        assertThat(homeService.summary(deck.user).get("viewedCount").asInt()).isEqualTo(6);
    }

    @Test
    void preparingMutableCannotBeSkippedAndResumesAtSameToken() throws Exception {
        sixProducts();
        var deck=new Deck("POPULAR");
        String update="UPDATE preference.swipe_slot SET slot_state=? WHERE session_id=? AND slot_no=3";
        db.update(update,"PREPARING",deck.session);
        deck.show(0);
        deck.move(0,false);
        deck.show(1);
        var waiting=deck.read(null);
        assertThat(waiting.get("cards").size()).isOne();
        assertThat(waiting.get("exhausted").asBoolean()).isFalse();
        assertThatThrownBy(() -> deck.move(1,false)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(SwipeErrorCode.CARD_NOT_READY));
        db.update(update,"READY",deck.session);
        assertThat(deck.read(null).at("/cards/1/cardToken")).isEqualTo(deck.cards.get(2).get("cardToken"));
        deck.move(1,false);
    }

    @Test
    void ordinaryChangesSkipPopularButSafetyChangesIncludeIt() throws Exception {
        sixProducts();
        var deck=new Deck("POPULAR");
        long version=db.queryForObject("SELECT revision FROM preference.onboarding WHERE user_id=?",Long.class,deck.user);
        wishes.change(deck.user,new WishCommand(UUID.randomUUID().toString(),0,WishCommand.Operation.WISH_ADD,
                List.of(new WishCommand.Target("1",null,null))));
        profiles.patch(deck.user,UUID.randomUUID(),version,new ProfilePatch("THREE_FOUR","WEEKLY_3_5",null,null));
        var session=swipes.active(deck.user).orElseThrow();
        assertThat(session.nav().path("refreshTail").asBoolean(false)).isFalse();
        assertThat(deck.read(null).at("/cards/0/wished").asBoolean()).isTrue();
        assertThat(db.queryForObject("SELECT count(*) FROM preference.recommendation_snapshot WHERE session_id=?",
                Integer.class,deck.session)).isEqualTo(2);
        profiles.patch(deck.user,UUID.randomUUID(),version+1,new ProfilePatch(null,null,
                new OnboardingRequest.Allergy(false,List.of("MILK"),List.of()),null));
        var safe=deck.read(null);
        assertThat(safe.get("cards").size()).isZero();
        assertThat(safe.get("exhausted").asBoolean()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings={"RESET","SCOPE","UNDO","SWIPE","REVOKE"})
    void delayedRefreshCannotOverwriteNewState(String change) throws Exception {
        sixProducts();
        var deck=new Deck("PERSONAL");
        deck.show(0);
        var pending=deck.move(0,false).get("pendingActionId").asString();
        deck.show(1);
        home.invalidateTail(deck.user,true);
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var firstCall=new java.util.concurrent.atomic.AtomicBoolean(true);
        duringDisplay=() -> {
            if (!firstCall.getAndSet(false)) {
                if ("SWIPE".equals(change)) throw new IllegalStateException("I06 offline");
                return;
            }
            entered.countDown();
            try { assertThat(release.await(15,TimeUnit.SECONDS)).isTrue(); }
            catch (InterruptedException ex) { throw new AssertionError(ex); }
        };
        var late=CompletableFuture.runAsync(() -> homeService.refresh(deck.user));
        try {
            assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
            switch (change) {
                case "RESET" -> resets.reset(deck.user,new ResetRequest(
                        UUID.randomUUID().toString(),deck.epoch));
                case "SCOPE" -> homeService.command(deck.user,"SCOPE",new HomeCommand.Scope(UUID.randomUUID().toString(),
                        deck.session,deck.generation,deck.epoch,"2","POPULAR","meat_egg","CARD",null,null,null,null));
                case "UNDO" -> swipe.execute(deck.user,SwipeCommand.Operation.UNDO,new SwipeCommand(
                        UUID.randomUUID().toString(),deck.session,deck.generation,deck.epoch,"2",
                        deck.cards.get(1).get("cardToken").asString(),null,null,null,null,null,pending,null));
                case "SWIPE" -> {
                    assertThat(deck.read(null).at("/cards/2/cardToken")).isEqualTo(deck.cards.get(3).get("cardToken"));
                    deck.move(1,false);
                    deck.show(2);
                    deck.move(2,false);
                    deck.show(3);
                    deck.move(3,false);
                }
                case "REVOKE" -> index.publish(null);
            }
        } finally {
            release.countDown();
        }
        assertThatThrownBy(() -> late.get(10,TimeUnit.SECONDS)).hasCauseInstanceOf(BusinessException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM preference.recommendation_snapshot WHERE session_id=? AND authority_revision=2",
                Integer.class,deck.session)).isZero();
        switch (change) {
            case "RESET" -> assertThat(swipes.active(deck.user)).isEmpty();
            case "SCOPE" -> assertThat(swipes.active(deck.user).orElseThrow().mode()).isEqualTo("POPULAR");
            case "UNDO" -> {
                var recovered=deck.read(null);
                assertThat(recovered.at("/cards/0/productId").asString()).isEqualTo("1");
                assertThat(recovered.at("/cards/1/productId").asString()).isEqualTo("2");
                assertThat(home.seen(deck.user,0,deck.session)).hasSize(2);
            }
            case "SWIPE" -> {
                var recovered=deck.read(null);
                assertThat(recovered.at("/cards/0/productId").asString()).isEqualTo("5");
                assertThat(recovered.at("/cards/1/productId").asString()).isEqualTo("6");
            }
            case "REVOKE" -> assertThatThrownBy(() -> deck.read(null)).isInstanceOf(BusinessException.class);
        }
    }

    private void mappedRelease() throws Exception {
        item.put("subcategoryId","a").putArray("attributeIds");
        var other = (ObjectNode) second.at("/items/0");
        other.put("subcategoryId","b").putNull("popularityScore");
        hash=CatalogVerifier.sha256(new org.erdtman.jcs.JsonCanonicalizer(
                json.writeValueAsString(List.of(item,other))).getEncodedUTF8());
        ((ObjectNode)first.get("manifest")).put("manifestHash",hash);
        ((ObjectNode)second.get("manifest")).put("manifestHash",hash);
        when(api.snapshot("test-only",Map.of("knownVersion","rec-a","knownManifestHash",hash)))
                .thenReturn(ApiResponse.ok(json.createObjectNode().put("status","UNCHANGED")
                        .put("catalogVersion","rec-a").put("manifestHash",hash)));
        sync.refresh();
        assertThat(index.current().personal()).hasSize(2);
        assertThat(index.current().popular()).hasSize(1);
    }

    private String unlockedUser() {
        String user=UUID.randomUUID().toString();
        db.update("INSERT INTO preference.user_preference(user_id,confirmed_like_count,personalization_unlocked) VALUES (?,10,true)",user);
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                    allergy_selection_status,completed_at) VALUES (?,'v1','[]','[]','NONE',now())
                """,user);
        return user;
    }

    private HomeSupply.Query personal(String user,long position) {
        var state=home.state(user);
        return new HomeSupply.Query(user,"s",state.epoch(),0,state.revision(),state.constraints(),
                "PERSONAL",null,null,null,null,2,position,List.of(),false);
    }

    @Test
    void approvedFoodUsesCurrentProfileAndLikeCountOnSyncedRelease(
            @Autowired CombinationContextRepository activity, @Autowired ProfileRepository users,
            @Autowired OnboardingCatalog catalog, @Autowired RankingProperties ranking) throws Exception {
        ((ObjectNode) second.at("/items/0")).put("productTypeId", "8110");
        mappedRelease();
        String user = unlockedUser();
        db.update("UPDATE preference.onboarding SET favorite_food_ids='[\"BUNSIK\"]' WHERE user_id=?", user);
        var path = Files.writeString(temp.resolve("food.json"), """
                {"schemaVersion":"1","catalogVersion":"rec-a","dictionaryVersion":"d1","mappingVersion":"foods-1",
                 "entries":[{"productId":"2","productVersion":"3","productTypeId":"8110",
                             "requiredAttributeIds":["11"],"foodIds":["BUNSIK"]}]}
                """);
        var mapping = new FoodMapping(FoodMapping.Mode.ACTIVE, path.toString(),
                CatalogVerifier.sha256(Files.readAllBytes(path)), catalog);
        var planner = new PersonalPlanner(home,activity,swipe,ranking,mapping,json);
        var active = new PopularHomeSupply(index,replicas,users,profiles,swipe,reader,json,planner,home);
        assertThat(supply.load(personal(user,0)).orElseThrow().cards().get(0).get("productId").asString())
                .isEqualTo("001");
        for (int likes : List.of(10,30,100,99)) {
            db.update("UPDATE preference.user_preference SET confirmed_like_count=? WHERE user_id=?", likes,user);
            var card = active.load(personal(user,0)).orElseThrow().cards().get(0);
            assertThat(card.get("productId").asString()).isEqualTo("2");
            assertThat(card.at("/selection/score").asDouble()).isEqualTo(1.25 / likes);
            assertThat(card.at("/selection/mappingVersion").asString()).isEqualTo("foods-1");
        }
    }

    @Test
    void personalExposureFreezesPositiveContributionAndResumesWithUnseenProduct() throws Exception {
        mappedRelease();
        var user=unlockedUser();
        db.update("""
                INSERT INTO preference.wishlist_event(event_id,user_id,command_id,product_id,event_type,preference_epoch,
                    activity_date,signal,frozen_attribute_ids,dictionary_version,scoring_policy_version)
                VALUES (?,?,?,'2','ADD',0,'2026-12-09',1.5,'["11"]','d1','wishlist-taste-e-w04-v1')
                """,user,user,user);
        db.update("INSERT INTO preference.wishlist VALUES ('2',?,?,now(),1)",user,user);
        var scope=new HomeCommand.Scope(UUID.randomUUID().toString(),null,null,null,null,
                "PERSONAL",null,"CARD",null,null,null,null);
        var response=homeService.command(user,"SCOPE",scope);
        var card=response.at("/cards/0");
        assertThat(card.path("productId").asString()).isEqualTo("2");
        assertThat(card.path("reasonAvailable").asBoolean()).isTrue();
        assertThat(card.has("selection")).isFalse();
        assertThat(response.at("/cards/1/reasonAvailable").asBoolean()).isFalse();
        String session=response.get("sessionId").asString();
        String epoch=response.get("epoch").asString();
        String generation=response.get("scopeGeneration").asString();
        assertThat(home.seen(user,0,session)).isEmpty();
        for (int i=0;i<2;i++) {
            homeService.command(user,"IMPRESSION",new HomeCommand.Impression(UUID.randomUUID().toString(),
                    session,generation,epoch,card.get("cardToken").asString(),"2026-12-28T01:00:00Z"));
        }
        assertThat(home.seen(user,0,session)).containsExactly(new HomeRepository.Seen("2","meat_egg","b"));
        var evidence=json.readTree(db.queryForObject("""
                SELECT delivery_context #>> '{firstExposure,selection}' FROM preference.swipe_slot
                 WHERE session_id=? AND exposed_at IS NOT NULL
                """,String.class,session));
        assertThat(evidence.get("attributeId").asString()).isEqualTo("11");
        assertThat(evidence.get("contribution").asDouble()).isEqualTo(0.3);
        assertThat(evidence.get("templateVersion").asString()).isEqualTo("t1");
        assertThat(evidence.get("message").asString()).isEqualTo("달콤한 맛을 좋아하셔서 추천해요.");
        var restart=new HomeCommand.Scope(UUID.randomUUID().toString(),session,generation,epoch,
                response.get("authorityRevision").asString(),"PERSONAL",null,"CARD",null,null,true,null);
        var remaining=homeService.command(user,"SCOPE",restart);
        assertThat(remaining.get("cards").size()).isOne();
        assertThat(remaining.at("/cards/0/productId").asString()).isEqualTo("001");
    }

    @Test
    void missingSubcategoriesDoNotExhaustPersonalOrBlockPopular() {
        sync.refresh();
        assertThat(supply.load(personal(unlockedUser(),0))).isEmpty();
        assertThat(supply.load(query(null,null))).isPresent();
    }

    @Test
    void exploreUsesPopularityAndFallsBackOnlyAfterSafetyFiltering() throws Exception {
        mappedRelease();
        var user=unlockedUser();
        var explore=supply.load(personal(user,3)).orElseThrow().cards().get(0);
        assertThat(explore.get("slotType").asString()).isEqualTo("EXPLORE");
        assertThat(explore.get("reasonAvailable").asBoolean()).isFalse();
        for (String id:List.of("001","2")) {
            db.update("""
                    INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,display_name,status)
                    VALUES(?,?,'DIRECT','PRODUCT',?,'excluded','ACTIVE')
                    """,UUID.randomUUID().toString(),user,id);
            var batch=supply.load(personal(user,3)).orElseThrow();
            if (id.equals("2")) {
                assertThat(batch.exhausted()).isTrue();
                assertThat(batch.cards()).isEmpty();
            } else {
                var fallback=batch.cards().get(0);
                assertThat(fallback.get("requestedSlotType").asString()).isEqualTo("EXPLORE");
                assertThat(fallback.get("slotType").asString()).isEqualTo("PERSONAL");
                assertThat(fallback.at("/selection/selectionReason").asString()).isEqualTo("PERSONALIZED_FALLBACK");
                assertThat(fallback.get("reasonAvailable").asBoolean()).isFalse();
            }
        }
    }

    @Test
    void rejectsInconsistentSelectionBeforeCountingExposure() throws Exception {
        mappedRelease();
        var user=unlockedUser();
        var response=homeService.command(user,"SCOPE",new HomeCommand.Scope(UUID.randomUUID().toString(),
                null,null,null,null,"PERSONAL",null,"CARD",null,null,null,null));
        var session=response.get("sessionId").asString();
        db.update("""
                UPDATE preference.swipe_slot SET delivery_context =
                    jsonb_set(delivery_context,'{selection,selectionReason}','"POPULAR_RANK"')
                WHERE session_id=?
                """,session);
        var impression=new HomeCommand.Impression(UUID.randomUUID().toString(),session,
                response.get("scopeGeneration").asString(),response.get("epoch").asString(),
                response.at("/cards/0/cardToken").asString(),"2026-12-28T01:00:00Z");
        assertThatThrownBy(() -> homeService.command(user,"IMPRESSION",impression))
                .isInstanceOf(com.yorijori.common.exception.BusinessException.class);
        assertThat(home.seen(user,0,session)).isEmpty();
        assertThat(swipes.receipt(user,impression.commandId())).isEmpty();
    }

    private HomeSupply.Query query(Long version,String cursor) {
        var user=home.state("u");
        return new HomeSupply.Query("u","s",user.epoch(),0,0,user.constraints(),"POPULAR",null,
                version,null,cursor,1,0,List.of(),true);
    }

    @Test
    void installsBothVersionsAndPaginatesWithRealSafetyChecks() {
        sync.refresh();
        assertThat(replicas.current()).contains(new CatalogReplicaRepository.Applied("rec-a",hash,"d1",
                "ingredient-"+"1".repeat(64)));
        assertThat(home.categories()).containsExactly(new HomeRepository.Category("meat_egg","고기·달걀",1));
        assertThat(home.products(List.of("001","2"),"rec-a")).hasSize(2);
        assertThat(swipes.exposureEvidence("001","rec-a").orElseThrow().at("/attributeIds/0").asString()).isEqualTo("11");
        assertThat(db.queryForList("SELECT DISTINCT catalog_version FROM preference.product_snapshot",String.class))
                .containsExactly("raw");
        var a=supply.load(query(null,null)).orElseThrow();
        assertThat(a.cards().get(0).get("productId").asString()).isEqualTo("001");
        var b=supply.load(query(a.version(),a.nextCursor())).orElseThrow();
        assertThat(b.cards().get(0).get("productId").asString()).isEqualTo("2");
        assertThat(b.nextCursor()).isNull();
        assertThatThrownBy(()->supply.load(query(a.version(),"bad"))).isInstanceOf(com.yorijori.common.exception.BusinessException.class);
        sync.refresh();
        verify(api,times(1)).copies(anyString(),anyMap());
        index.publish(null);
        sync.refresh();
        verify(api,times(2)).copies(anyString(),anyMap());
        assertThat(index.current()).isNotNull();
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,display_name,status)
                VALUES('d','u','DIRECT','INGREDIENT','i','i','ACTIVE')
                """);
        assertThat(supply.load(query(null,null))).isEmpty();
    }

    @Test
    void popularScopeUsesInstalledViewAndRejectsNewExposureWhenUnavailable() {
        sync.refresh();
        var scope=new com.yorijori.preference.dto.HomeCommand.Scope(UUID.randomUUID().toString(),
                null,null,null,null,"POPULAR","meat_egg","CARD",null,null,null,null);
        var result=homeService.command("u","SCOPE",scope);
        assertThat(result.at("/cards/0/productId").asString()).isEqualTo("001");
        assertThat(result.at("/cards/1/productId").asString()).isEqualTo("2");
        assertThat(result.at("/cards/0/discountPrice").asLong()).isEqualTo(900);
        var query=new com.yorijori.preference.dto.HomeCommand.Products(result.get("sessionId").asString(),
                result.get("scopeGeneration").asString(),result.get("epoch").asString(),
                result.get("snapshotVersion").asString(),"meat_egg",null,null,true,20);
        assertThat(homeService.products("u",query).get("items").size()).isEqualTo(2);
        assertThat(homeService.command("u","SCOPE",scope)).isEqualTo(json.readTree(json.writeValueAsString(result)));
        verify(api,times(2)).display(anyString(),any());
        index.publish(null);
        assertThatThrownBy(()->homeService.command("u","SCOPE",new com.yorijori.preference.dto.HomeCommand.Scope(
                UUID.randomUUID().toString(),null,null,null,null,"POPULAR",null,"CARD",null,null,null,null)))
                .isInstanceOf(com.yorijori.common.exception.BusinessException.class);
    }

    @Test
    void transactionRollsBackWhenLocalRevisionIsNewer() {
        db.update("""
                INSERT INTO preference.product_snapshot(product_id,name,catalog_version,source_revision)
                VALUES ('2','new','raw2',4)
                """);
        sync.refresh();
        assertThat(replicas.current()).isEmpty();
        assertThat(db.queryForList("SELECT name FROM preference.product_snapshot",String.class)).containsExactly("new");
        assertThat(db.queryForObject("SELECT count(*) FROM preference.attribute_definition_snapshot",Integer.class)).isZero();
    }

    @Test
    void rejectsChangedDictionaryEvenWhenItemHashIsValid() throws Exception {
        Files.writeString(temp.resolve("attrs.json"),"[]");
        assertThatThrownBy(()->verifier.verify("rec-a",first.get("manifest"),reader.items(first)))
                .hasMessage("dictionary hash");
    }

    @Test
    void doesNotSilentlyDropConflictingCategoriesOrAllergenEvidence() throws Exception {
        var items=reader.items(first);
        var manifest=(ObjectNode)first.get("manifest");
        item.put("categoryName","다른 이름");
        manifest.put("manifestHash",CatalogVerifier.sha256(new org.erdtman.jcs.JsonCanonicalizer(
                json.writeValueAsString(items)).getEncodedUTF8()));
        assertThatThrownBy(()->verifier.verify("rec-a",manifest,items)).hasMessage("category");
        item.put("categoryName","고기·달걀").putArray("allergenIds").add("MILK");
        manifest.put("manifestHash",CatalogVerifier.sha256(new org.erdtman.jcs.JsonCanonicalizer(
                json.writeValueAsString(items)).getEncodedUTF8()));
        assertThatThrownBy(()->verifier.verify("rec-a",manifest,items)).hasMessage("allergen evidence");
    }

    @Test
    void rejectsMixedRepeatedAndTamperedPages() {
        second.put("catalogVersion","other");
        assertThatThrownBy(()->reader.items(first)).hasMessage("mixed release");
        second.put("catalogVersion","rec-a").put("nextCursor","next");
        assertThatThrownBy(()->reader.items(first)).hasMessage("cursor loop");
        second.putNull("nextCursor");
        item.put("unexpected","changed");
        assertThatThrownBy(()->verifier.verify("rec-a",first.get("manifest"),reader.items(first))).hasMessage("manifest hash");
        sync.refresh();
        assertThat(replicas.current()).isEmpty();
    }

    @Test
    void requiresCompleteIngredientsOnlyForConstrainedUsersAndExcludesBothAllergenRelations() {
        var plain=new ProfileService.Safety(true,Set.of(),Set.of(),Set.of());
        assertThat(swipe.eligible("001","d1",item,plain)).isTrue();
        for (String code:List.of("EGG","MILK")) {
            assertThat(swipe.eligible("001","d1",item,
                    new ProfileService.Safety(true,Set.of(code),Set.of(),Set.of()))).isFalse();
        }
        var limited=new ProfileService.Safety(true,Set.of(),Set.of("i"),Set.of());
        assertThat(swipe.eligible("001","d1",item,limited)).isFalse();
        item.put("ingredientInfoStatus","COMPLETE");
        assertThat(swipe.eligible("001","d1",item,limited)).isTrue();
        item.putArray("ingredientIds").add("i");
        assertThat(swipe.eligible("001","d1",item,limited)).isFalse();
    }

    @Test
    void requiresVerifiedAllergensOnlyForUsersWithAllergies() {
        unverifiedAllergens();
        assertThat(swipe.eligible("001","d1",item,new ProfileService.Safety(true,Set.of(),Set.of(),Set.of()))).isTrue();
        assertThat(swipe.eligible("001","d1",item,new ProfileService.Safety(true,Set.of("EGG"),Set.of(),Set.of()))).isFalse();
        // 알레르기 응답을 해석하지 못한 회원은 알레르기 없음으로 보지 않는다.
        assertThat(swipe.eligible("001","d1",item,new ProfileService.Safety(false,Set.of(),Set.of(),Set.of()))).isFalse();
        // 재료 제약은 알레르기 여부와 따로 본다.
        assertThat(swipe.eligible("001","d1",item,new ProfileService.Safety(true,Set.of(),Set.of("i"),Set.of()))).isFalse();
    }

    @Test
    void unknownMappingBlocksOnlyThatUserAndKeepsTheOriginal() {
        db.update("""
                INSERT INTO preference.catalog_replica_state(catalog_version,dictionary_version,manifest_hash)
                VALUES ('previous','old',repeat('a',64))
                """);
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,display_name,status)
                VALUES('d','u','DIRECT','INGREDIENT','i','i','ACTIVE')
                """);
        sync.refresh();
        // 등록 재료판을 모르는 한 사람 때문에 전체 전환을 막지 않는다. 그 사용자만 공급을 멈춘다.
        assertThat(index.current()).isNotNull();
        assertThat(replicas.current().orElseThrow().version()).isEqualTo("rec-a");
        assertThat(profiles.unresolved("u")).extracting(ProfileService.Unresolved::reason).containsExactly("ORIGIN_UNKNOWN");
        assertThat(supply.load(query(null,null))).isEmpty();
        assertThat(db.queryForObject("SELECT target_id FROM preference.user_constraint",String.class)).isEqualTo("i");
    }

    @Test
    void handlesFullPageBoundaryAndVerifiesOriginalOrder() throws Exception {
        var rows=first.putArray("items");
        for (int n=0;n<500;n++) rows.add(item.deepCopy().put("productId","p"+(1000+n)));
        first.putNull("nextCursor");
        var manifest=(ObjectNode)first.get("manifest");
        manifest.put("itemCount",500);
        assertThat(reader.items(first)).hasSize(500);
        first.put("nextCursor","next");
        manifest.put("itemCount",501);
        second.set("manifest",manifest);
        second.putArray("items").add(item.deepCopy().put("productId","p1500"));
        var items=reader.items(first);
        assertThat(items).hasSize(501);
        manifest.put("manifestHash",CatalogVerifier.sha256(new org.erdtman.jcs.JsonCanonicalizer(
                json.writeValueAsString(items)).getEncodedUTF8()));
        assertThat(verifier.verify("rec-a",manifest,items).items()).hasSize(501);
        items.set(500,items.get(499));
        manifest.put("manifestHash",CatalogVerifier.sha256(new org.erdtman.jcs.JsonCanonicalizer(
                json.writeValueAsString(items)).getEncodedUTF8()));
        assertThatThrownBy(()->verifier.verify("rec-a",manifest,items)).hasMessage("order or duplicate");
    }

    @Test
    void revokedKnownVersionStopsDbReadersAndNextPollOmitsKnownPair() {
        sync.refresh();
        var revoked=mock(feign.FeignException.Conflict.class);
        when(revoked.contentUTF8()).thenReturn("{\"error\":{\"code\":\"SNAPSHOT_REVOKED\"}}");
        var known=Map.of("knownVersion","rec-a","knownManifestHash",hash);
        doThrow(revoked).when(api).snapshot("test-only",known);
        clearInvocations(api);
        sync.refresh();
        assertThat(index.current()).isNull();
        assertThat(replicas.current()).isEmpty();
        assertThat(home.categories()).isEmpty();
        assertThat(home.products(List.of("001"),"rec-a")).isEmpty();
        assertThat(swipes.exposureEvidence("001","rec-a")).isEmpty();
        assertThat(db.queryForObject("SELECT count(*) FROM preference.product_snapshot",Integer.class)).isEqualTo(2);
        verify(api,only()).snapshot("test-only",known);

        clearInvocations(api);
        doThrow(new IllegalStateException("no new release")).when(api).snapshot("test-only",Map.of("size","500"));
        sync.refresh();
        verify(api,only()).snapshot("test-only",Map.of("size","500"));
        assertThat(replicas.current()).isEmpty();
    }

    @Test
    void replacementComesDirectlyOnKnownRequestAndLateRevocationDoesNotRemoveIt() {
        sync.refresh();
        var replacement=first.deepCopy().put("catalogVersion","rec-b");
        var last=second.deepCopy().put("catalogVersion","rec-b");
        var manifest=(ObjectNode)replacement.get("manifest");
        manifest.put("popularityVersion","raw-b");
        last.set("manifest",manifest);
        doReturn(ApiResponse.ok(replacement)).when(api).snapshot("test-only",
                Map.of("knownVersion","rec-a","knownManifestHash",hash));
        doReturn(ApiResponse.ok(last)).when(api).snapshot("test-only",Map.of("cursor","next"));
        doReturn(ApiResponse.ok(json.createObjectNode().put("status","UNCHANGED")
                .put("catalogVersion","rec-b").put("manifestHash",hash))).when(api).snapshot("test-only",
                Map.of("knownVersion","rec-b","knownManifestHash",hash));
        clearInvocations(api);
        sync.refresh();
        verify(api,never()).snapshot("test-only",Map.of("size","500"));
        replicas.revoke("rec-a");
        assertThat(replicas.current().orElseThrow().version()).isEqualTo("rec-b");
        assertThat(index.current().state().version()).isEqualTo("rec-b");
        assertThat(home.products(List.of("001"),"rec-b")).hasSize(1);
    }

    @Test
    void restartsExpiredCursorButNeverPublishesRevokedPages() {
        var expired=mock(feign.FeignException.Conflict.class);
        when(expired.contentUTF8()).thenReturn("{\"error\":{\"code\":\"SNAPSHOT_CURSOR_EXPIRED\"}}");
        var revoked=mock(feign.FeignException.Conflict.class);
        when(revoked.contentUTF8()).thenReturn("{\"error\":{\"code\":\"SNAPSHOT_REVOKED\"}}");
        doThrow(expired).doReturn(ApiResponse.ok(second)).doThrow(revoked)
                .when(api).snapshot("test-only",Map.of("cursor","next"));
        sync.refresh();
        assertThat(index.current()).isNotNull();
        verify(api,times(2)).snapshot("test-only",Map.of("size","500"));
        index.publish(null);
        sync.refresh();
        assertThat(index.current()).isNull();
        verify(api,times(3)).snapshot("test-only",Map.of("size","500"));
        verify(api,times(1)).copies(anyString(),anyMap());
        assertThat(replicas.current()).isEmpty();
    }

    @Test
    void outageRetainsVerifiedView() {
        sync.refresh();
        assertThat(index.current()).isNotNull();
        doThrow(new IllegalStateException("unavailable")).when(api).snapshot(anyString(),anyMap());
        sync.refresh();
        assertThat(index.allows("rec-a")).isTrue();
        assertThat(replicas.current()).isPresent();
        assertThat(supply.load(query(null,null))).isPresent();
    }

    @Test
    void newerCopyAfterPublicationDoesNotDisplaceVerifiedView() {
        sync.refresh();
        var active=index.current();
        first.put("catalogVersion","rec-b");
        second.put("catalogVersion","rec-b");
        var changed=json.createObjectNode().put("hasNext",false);
        changed.putArray("items").add(copy.deepCopy().put("sourceRevision","4").put("discountPrice",950))
                .add(copy.deepCopy().put("productId","2"));
        doAnswer(call->{
            assertThat(index.current()).isSameAs(active);
            return ApiResponse.ok(changed);
        }).when(api).copies("test-only",Map.of("size","500"));
        doReturn(ApiResponse.ok(first)).when(api).snapshot("test-only",
                Map.of("knownVersion","rec-a","knownManifestHash",hash));
        sync.refresh();
        verify(api,times(2)).copies(anyString(),anyMap());
        assertThat(index.current()).isSameAs(active);
        assertThat(replicas.current()).contains(active.state());
    }

    @Test
    void changedConstraintsDuringDisplayCannotOpenSession() {
        sync.refresh();
        var state=home.state("u");
        var scope=new com.yorijori.preference.dto.HomeCommand.Scope(UUID.randomUUID().toString(),
                null,null,null,null,"POPULAR","meat_egg","CARD",null,null,null,null);
        duringDisplay=()->db.update("UPDATE preference.user_preference SET constraint_version=constraint_version+1 WHERE user_id='u'");
        assertThatThrownBy(()->homeService.command("u","SCOPE",scope))
                .isInstanceOf(com.yorijori.common.exception.BusinessException.class);
        assertThat(home.state("u").constraints()).isEqualTo(state.constraints()+1);
        assertThat(home.state("u").generation()).isEqualTo(state.generation());
        assertThat(swipes.receipt("u",scope.commandId())).isEmpty();
    }

    @Test
    void twelveWaitingDisplaysLeaveConnectionsAndUserLockAvailable() throws Exception {
        sync.refresh();
        var scope=new com.yorijori.preference.dto.HomeCommand.Scope(UUID.randomUUID().toString(),
                null,null,null,null,"POPULAR","meat_egg","CARD",null,null,null,null);
        var result=homeService.command("u","SCOPE",scope);
        var query=new com.yorijori.preference.dto.HomeCommand.Products(result.get("sessionId").asString(),
                result.get("scopeGeneration").asString(),result.get("epoch").asString(),
                result.get("snapshotVersion").asString(),"meat_egg",null,null,true,20);
        var waiting=new CountDownLatch(12);
        var release=new CountDownLatch(1);
        duringDisplay=()->{
            waiting.countDown();
            try {
                assertThat(release.await(20,TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        };
        var pool=Executors.newFixedThreadPool(13);
        List<Future<JsonNode>> pages=new ArrayList<>();
        try {
            for (int i=0;i<12;i++) pages.add(pool.submit(()->homeService.products("u",query)));
            assertThat(waiting.await(10,TimeUnit.SECONDS)).isTrue();
            var categories=pool.submit(()->homeService.categories("u"));
            assertThat(categories.get(3,TimeUnit.SECONDS).get("items").size()).isEqualTo(2);
            release.countDown();
            for (var page:pages) assertThat(page.get(10,TimeUnit.SECONDS).get("items").size()).isEqualTo(2);
        } finally {
            release.countDown();
            pool.shutdownNow();
            pool.awaitTermination(10,TimeUnit.SECONDS);
        }
    }
}
