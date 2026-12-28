package com.yorijori.preference.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.preference.client.CatalogReader;
import com.yorijori.preference.client.CatalogSnapshotApi;
import com.yorijori.preference.dto.HomeCommand;
import com.yorijori.preference.dto.SwipeCommand;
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
    @Autowired CatalogReader reader;
    @Autowired HomeRepository home;
    @Autowired SwipeRepository swipes;
    @Autowired HomeService homeService;
    @Autowired SwipeService swipe;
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

    @BeforeEach
    void prepare() throws Exception {
        db.execute("TRUNCATE preference.product_attribute_snapshot,preference.attribute_definition_snapshot,"
                +"preference.product_snapshot,preference.catalog_replica_state,preference.user_constraint");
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
        sync=new CatalogSync(reader,verifier,replicas,index,json);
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
                .put("mappingVersion","home-category-v1.0").put("popularityVersion","raw").put("itemCount",2).put("manifestHash",hash);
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
            rows.add(copy.deepCopy().put("productId",id));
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
            home.invalidateTail(user);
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
        assertThat(replicas.current()).contains(new CatalogReplicaRepository.Applied("rec-a",hash,"d1"));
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
    void blocksUnknownMappingAndDoesNotLosePreviousState() {
        db.update("""
                INSERT INTO preference.catalog_replica_state(catalog_version,dictionary_version,manifest_hash)
                VALUES ('previous','old',repeat('a',64))
                """);
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,display_name,status)
                VALUES('d','u','DIRECT','INGREDIENT','i','i','ACTIVE')
                """);
        sync.refresh();
        assertThat(index.current()).isNull();
        assertThat(replicas.current().orElseThrow().version()).isEqualTo("previous");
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
