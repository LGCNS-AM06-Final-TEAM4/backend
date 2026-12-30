package com.yorijori.preference.service;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.preference.client.CatalogReader;
import com.yorijori.preference.client.CatalogSnapshotApi;
import com.yorijori.preference.dto.HomeCommand;
import com.yorijori.preference.dto.SwipeCommand;
import com.yorijori.preference.dto.WishCommand;
import com.yorijori.preference.exception.SwipeErrorCode;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.repository.SwipeRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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

/** WBS 3.3.1. 실제 PostgreSQL과 Catalog 대역으로 재계산 복구, 지표, 20장 이상 공급을 확인한다. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties={"spring.cloud.config.enabled=false","eureka.client.enabled=false",
        "spring.data.redis.password=test-only","management.health.redis.enabled=false","INTERNAL_API_KEY=test-only",
        "preference.snapshot.enabled=true","preference.snapshot.initial-delay-ms=3600000",
        "preference.home.approved-dictionary=d1","preference.home.approved-safety-metadata=v1",
        // 느린 실행 환경의 지연과 의도한 시간 초과를 구분하려고 예산만 넉넉히 둔다.
        "preference.recommendation.budget=2s",
        "management.endpoints.web.exposure.include=prometheus","management.prometheus.metrics.export.enabled=true"})
@Testcontainers(disabledWithoutDocker=true)
@Tag("postgres")
class RecommendationStabilityPostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema","preference");
    private static final int PRODUCTS=48, HOMES=6;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @Autowired CatalogReplicaRepository replicas;
    @Autowired IngredientRemapService ingredients;
    @Autowired CatalogReader reader;
    @Autowired CatalogIndex index;
    @Autowired HomeRepository home;
    @Autowired SwipeRepository swipes;
    @Autowired HomeService homeService;
    @Autowired SwipeService swipe;
    @Autowired WishService wishes;
    @Autowired ActivityService activity;
    @Autowired RecommendationQueue queue;
    @Autowired MeterRegistry registry;
    @Value("${local.server.port}") int port;
    @MockitoBean CatalogSnapshotApi api;
    @TempDir Path temp;
    private Runnable duringDisplay=() -> {};

    @AfterEach
    void settle() {
        duringDisplay=() -> {};
        idle();
    }

    private void idle() { await().atMost(20,TimeUnit.SECONDS).until(queue::idle); }

    private void release(int products, int popular) throws Exception {
        db.execute("TRUNCATE preference.product_attribute_snapshot,preference.attribute_definition_snapshot,"
                +"preference.product_snapshot,preference.catalog_replica_state,preference.user_constraint CASCADE");
        index.publish(null);
        Path file=Files.writeString(temp.resolve("attrs.json"),"""
                [{"id":11,"scope":"food","kind":"taste","value":"sweet","match_eligible":true},
                 {"id":12,"scope":"food","kind":"taste","value":"salty","match_eligible":true}]
                """);
        String digest=CatalogVerifier.sha256(Files.readAllBytes(file));
        var items=new ArrayList<ObjectNode>();
        var copies=json.createObjectNode().put("hasNext",false);
        var rows=copies.putArray("items");
        for (int i=0;i<products;i++) {
            String id="p"+(100+i), group="home"+i%HOMES;
            var item=(ObjectNode)json.readTree("""
                    {"productVersion":"3","recommendable":true,"saleStatus":"ON_SALE","departmentId":"34",
                     "productTypeId":"t","price":{"amount":900,"currency":"KRW"},"safetyMetadataVersion":"v1",
                     "safetyInfoStatus":"COMPLETE","ingredientInfoStatus":"COMPLETE","ingredientIds":[],
                     "allergenIds":["MILK"],"allergens":[{"allergenCode":"MILK","relationType":"CONTAINS",
                     "verificationStatus":"VERIFIED"}]}
                    """);
            item.put("productId",id).put("categoryId",group).put("homeCategoryId",group).put("categoryName",group)
                    .put("subcategoryId",group+"-"+i/HOMES%4);
            item.putArray("attributeIds").add(i%3==0 ? "11" : "12");
            // 인기 순서는 상품 ID의 역순이라 개인화 동점 순서와 구분된다.
            if (i>=products-popular) item.put("popularityScore",i); else item.putNull("popularityScore");
            items.add(item);
            rows.add(((ObjectNode)json.readTree("""
                    {"name":"상품","price":1000,"discountPrice":900,"soldOut":false,"saleStatus":"ON_SALE",
                     "catalogVersion":"raw","sourceRevision":"3","deletedAt":null,"reviewCount":8,"rating":4,"ingredients":[]}
                    """)).put("productId",id));
        }
        String hash=CatalogVerifier.sha256(new org.erdtman.jcs.JsonCanonicalizer(json.writeValueAsString(items)).getEncodedUTF8());
        var release=json.createObjectNode().put("status","AVAILABLE").put("catalogVersion","rec-a").putNull("nextCursor");
        release.putObject("manifest").put("dictionaryVersion","d1").put("dictionaryContentSha256",digest)
                .put("mappingVersion","home-category-v1.0").put("popularityVersion","raw").put("itemCount",products)
                .put("manifestHash",hash).put("ingredientReleaseVersion","ingredient-"+"1".repeat(64));
        release.set("items",json.valueToTree(items));
        when(api.copies("test-only",Map.of("size","500"))).thenReturn(ApiResponse.ok(copies));
        when(api.snapshot("test-only",Map.of("size","500"))).thenReturn(ApiResponse.ok(release));
        when(api.snapshot("test-only",Map.of("knownVersion","rec-a","knownManifestHash",hash)))
                .thenReturn(ApiResponse.ok(json.createObjectNode().put("status","UNCHANGED")
                        .put("catalogVersion","rec-a").put("manifestHash",hash)));
        when(api.display(eq("test-only"),any())).thenAnswer(call -> {
            duringDisplay.run();
            var response=json.createObjectNode();
            response.putArray("missingProductIds");
            var cards=response.putArray("items");
            for (String id : call.<CatalogSnapshotApi.DisplayRequest>getArgument(1).productIds()) {
                cards.addObject().put("productId",id).put("productVersion","3").put("name","상품").put("saleStatus","ON_SALE")
                        .put("imageVersion","img").put("imageUrl","img.jpg")
                        .putObject("price").put("currency","KRW").put("amount",900);
            }
            return ApiResponse.ok(response);
        });
        new CatalogSync(reader,new CatalogVerifier(json,"d1","v1",file.toString(),digest),replicas,index,ingredients,json).refresh();
        assertThat(index.current().personal()).hasSize(products);
        assertThat(index.current().popular()).hasSize(popular);
    }

    /** 화면과 같은 순서로 표시 확인 → 스와이프 → 선취를 반복한다. */
    private class Deck {
        final String user=UUID.randomUUID().toString();
        final String session, generation, epoch;
        JsonNode page;

        Deck() {
            db.update("INSERT INTO preference.user_preference(user_id,confirmed_like_count,personalization_unlocked) VALUES (?,10,true)",user);
            db.update("""
                    INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                        allergy_selection_status,completed_at) VALUES (?,'v1','[]','[]','NONE',now())
                    """,user);
            var opened=homeService.command(user,"SCOPE",new HomeCommand.Scope(id(),null,null,null,null,
                    "PERSONAL",null,"CARD",null,null,null,null));
            session=opened.get("sessionId").asString();
            generation=opened.get("scopeGeneration").asString();
            epoch=opened.get("epoch").asString();
            read(opened.get("nextCursor").asString());
            page=read(null);
        }

        JsonNode read(String cursor) {
            return homeService.cards(user,new HomeCommand.Cards(session,generation,cursor,null));
        }

        JsonNode card(int i) { return page.get("cards").get(i); }
        List<String> tokens() { return page.get("cards").valueStream().map(c -> c.get("cardToken").asString()).toList(); }

        void show() {
            homeService.command(user,"IMPRESSION",new HomeCommand.Impression(id(),session,generation,epoch,
                    card(0).get("cardToken").asString(),"2026-12-28T01:00:00Z"));
        }

        JsonNode swipe() {
            var card=card(0);
            return swipe.execute(user,SwipeCommand.Operation.SWIPE,new SwipeCommand(id(),session,generation,epoch,
                    Long.toString(home.state(user).revision()),card.get("cardToken").asString(),card.get("productId").asString(),
                    SwipeCommand.Direction.RIGHT,SwipeCommand.SlotType.valueOf(card.get("slotType").asString()),
                    null,null,null,null)).body();
        }

        // 첫 스와이프는 대기 상태로만 남는다. 두 번째 스와이프가 첫 행동을 확정한다.
        void confirmOne() {
            show();
            swipe();
            page=read(null);
            show();
            assertThat(swipe().get("confirmedActionId").asString()).isNotBlank();
        }

        boolean dirty() { return swipes.active(user).orElseThrow().nav().path("refreshTail").asBoolean(false); }

        long snapshots(long revision) {
            return db.queryForObject("SELECT count(*) FROM preference.recommendation_snapshot WHERE session_id=? AND authority_revision=?",
                    Long.class,session,revision);
        }
    }

    private static String id() { return UUID.randomUUID().toString(); }

    private double count(String name, String... tags) { return registry.get(name).tags(tags).counter().count(); }

    private long timed(String name, String... tags) {
        return registry.find(name).tags(tags).timers().stream().mapToLong(t -> t.count()).sum();
    }

    @Test
    void temporaryFailureIsRetriedAndPublishedWithoutTouchingProtectedCards() throws Exception {
        release(PRODUCTS,PRODUCTS);
        var deck=new Deck();
        var before=deck.tokens();
        double retries=count(RecommendationMetrics.RETRIES,"reason","transient");
        double failures=count(RecommendationMetrics.FAILURES,"trigger","background","reason","transient");
        long published=timed(RecommendationMetrics.PUBLICATION,"trigger","background");
        long actions=timed(RecommendationMetrics.ACTION_PUBLICATION);
        var calls=new AtomicInteger();
        duringDisplay=() -> { if (calls.incrementAndGet()<=2) throw new IllegalStateException("I06 offline"); };
        deck.confirmOne();
        idle();

        assertThat(calls.get()).isEqualTo(3);
        assertThat(deck.dirty()).isFalse();
        assertThat(deck.snapshots(home.state(deck.user).revision())).isOne();
        deck.page=deck.read(null);
        assertThat(deck.tokens().subList(0,2)).isEqualTo(before.subList(2,4));
        assertThat(deck.tokens().get(2)).isNotEqualTo(before.get(4));
        assertThat(count(RecommendationMetrics.RETRIES,"reason","transient")-retries).isEqualTo(2);
        assertThat(count(RecommendationMetrics.FAILURES,"trigger","background","reason","transient")-failures).isEqualTo(2);
        assertThat(timed(RecommendationMetrics.PUBLICATION,"trigger","background")-published).isOne();
        assertThat(timed(RecommendationMetrics.ACTION_PUBLICATION)-actions).isOne();
    }

    @Test
    void exhaustedRetriesKeepActionAndCardsUntilNextReadRecovers() throws Exception {
        release(PRODUCTS,PRODUCTS);
        var deck=new Deck();
        var before=deck.tokens();
        double abandoned=count(RecommendationMetrics.ABANDONED,"reason","transient");
        duringDisplay=() -> { throw new IllegalStateException("I06 offline"); };
        deck.confirmOne();
        idle();

        assertThat(count(RecommendationMetrics.ABANDONED,"reason","transient")-abandoned).isOne();
        assertThat(db.queryForList("SELECT status FROM preference.swipe_action WHERE user_id=? ORDER BY event_ord NULLS LAST",
                String.class,deck.user)).containsExactly("CONFIRMED","PENDING");
        assertThat(home.state(deck.user).likes()).isEqualTo(11);
        assertThat(deck.dirty()).isTrue();
        // 예약된 카드는 토큰까지 그대로 남고, 소진으로 바뀌지 않는다.
        deck.page=deck.read(null);
        assertThat(deck.tokens()).startsWith(before.subList(2,before.size()).toArray(String[]::new));
        assertThat(deck.page.get("exhausted").asBoolean()).isFalse();
        assertThat(home.seen(deck.user,0,deck.session)).hasSize(2);
        idle();

        // 메모리의 작업은 이미 없다. 재시작이나 대기열 포화 뒤처럼 DB의 갱신 필요 상태만으로 복구한다.
        duringDisplay=() -> {};
        deck.read(null);
        idle();
        assertThat(deck.dirty()).isFalse();
        deck.page=deck.read(null);
        assertThat(deck.tokens().subList(0,2)).isEqualTo(before.subList(2,4));
        assertThat(deck.tokens().get(2)).isNotEqualTo(before.get(4));
    }

    @Test
    void lateCalculationIsNotPublishedAndIsRetriedAfterItEnds() throws Exception {
        release(PRODUCTS,PRODUCTS);
        var deck=new Deck();
        double timeouts=count(RecommendationMetrics.FAILURES,"trigger","background","reason","timeout");
        var calls=new AtomicInteger();
        var running=new AtomicInteger();
        var overlap=new AtomicInteger();
        duringDisplay=() -> {
            if (running.incrementAndGet()>1) overlap.incrementAndGet();
            try {
                if (calls.incrementAndGet()==1) {
                    TimeUnit.MILLISECONDS.sleep(2200);
                    // 늦게 끝난 계산이 발행되지 않았는지는 아래 발행 건수로 확인한다.
                }
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } finally {
                running.decrementAndGet();
            }
        };
        deck.confirmOne();
        idle();
        assertThat(calls.get()).isEqualTo(2);
        assertThat(overlap.get()).isZero();
        assertThat(count(RecommendationMetrics.FAILURES,"trigger","background","reason","timeout")-timeouts).isOne();
        assertThat(deck.snapshots(home.state(deck.user).revision())).isOne();
        assertThat(deck.dirty()).isFalse();
    }

    @Test
    void changeDuringRetryIsCalculatedFromLatestStateOnly() throws Exception {
        release(PRODUCTS,PRODUCTS);
        var deck=new Deck();
        double discarded=count(RecommendationMetrics.DISCARDED,"trigger","background");
        var calls=new AtomicInteger();
        duringDisplay=() -> {
            int call=calls.incrementAndGet();
            if (call==1) throw new IllegalStateException("I06 offline");
            // 재시도 계산 도중 찜이 확정된다. 이 계산 결과는 이미 이전 판이다.
            if (call==2) wishes.change(deck.user,new WishCommand(id(),0,WishCommand.Operation.WISH_ADD,
                    List.of(new WishCommand.Target("p147",null,null))));
        };
        deck.confirmOne();
        idle();
        long latest=home.state(deck.user).revision();
        // 세션 시작 1, 스와이프 두 번 3, 찜 4. 3에서 계산한 결과는 남지 않는다.
        assertThat(latest).isEqualTo(4);
        assertThat(deck.snapshots(3)).isZero();
        assertThat(deck.snapshots(latest)).isOne();
        assertThat(count(RecommendationMetrics.DISCARDED,"trigger","background")-discarded).isOne();
        assertThat(deck.dirty()).isFalse();
    }

    @Test
    void catalogReplacedDuringCalculationIsRecalculatedOnTheNewView() throws Exception {
        release(PRODUCTS,PRODUCTS);
        var deck=new Deck();
        var view=index.current();
        var calls=new AtomicInteger();
        duringDisplay=() -> {
            // 같은 내용이라도 교체된 색인으로 계산한 결과만 쓴다.
            if (calls.incrementAndGet()==1) index.publish(new CatalogIndex.View(view.state(),view.copies(),view.personal(),
                    view.popular(),view.categories()));
        };
        deck.confirmOne();
        idle();
        assertThat(calls.get()).isEqualTo(2);
        assertThat(deck.dirty()).isFalse();
        assertThat(deck.snapshots(home.state(deck.user).revision())).isOne();
    }

    @Test
    void delayedPreparationIsNotReportedAsExhaustion() throws Exception {
        release(14,14);
        var deck=new Deck();
        var last=deck.read(deck.page.get("nextCursor").asString());
        assertThat(last.get("cards").size()).isEqualTo(2);
        String tail=last.get("nextCursor").asString();
        // 아직 계산하지 못한 상태와 계산해서 남은 후보가 없음을 확인한 상태를 구분한다.
        duringDisplay=() -> { throw new IllegalStateException("I06 offline"); };
        assertThatThrownBy(() -> deck.read(tail)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(SwipeErrorCode.CARDS_NOT_READY));
        duringDisplay=() -> {};
        var recovered=deck.read(tail);
        assertThat(recovered.get("cards").size()).isEqualTo(2);
        assertThat(recovered.get("exhausted").asBoolean()).isFalse();
        var end=deck.read(recovered.get("nextCursor").asString());
        assertThat(end.get("cards").isEmpty()).isTrue();
        assertThat(end.get("exhausted").asBoolean()).isTrue();
    }

    private record Shown(String product, JsonNode selection) {}

    /** 스와이프마다 비동기 재계산을 끝낸 뒤 다음 카드로 넘어가며 실제 최초 노출 근거를 모은다. */
    private List<Shown> supply(Deck deck, int size) {
        for (int i=0;i<size;i++) {
            assertThat(deck.page.get("cards").size()).as("%d번째 현재·다음 카드",i+1).isGreaterThanOrEqualTo(2);
            String next=deck.card(1).get("cardToken").asString();
            deck.show();
            deck.swipe();
            idle();
            deck.page=deck.read(null);
            // 재계산과 상관없이 보여 주기로 한 다음 카드가 현재 카드가 된다.
            assertThat(deck.card(0).get("cardToken").asString()).isEqualTo(next);
            if (deck.page.get("cards").size()<3) {
                deck.read(deck.page.get("nextCursor").asString());
                deck.page=deck.read(null);
            }
        }
        return db.query("""
                SELECT product_id,delivery_context #>> '{firstExposure,selection}' FROM preference.swipe_slot
                 WHERE session_id=? AND exposed_at IS NOT NULL ORDER BY exposed_at
                """,(r,i) -> new Shown(r.getString(1),json.readTree(r.getString(2))),deck.session);
    }

    private void assertPlacement(List<Shown> cards) {
        assertThat(cards).extracting(Shown::product).doesNotHaveDuplicates();
        for (int i=0;i<cards.size();i++) {
            var s=cards.get(i).selection();
            assertThat(s.get("ordinal").asInt()).isEqualTo(i+1);
            boolean explore=Set.of(4,7,0).contains((i+1)%10);
            assertThat(s.get("requestedType").asString()).as("%d번째",i+1).isEqualTo(explore ? "EXPLORE" : "PERSONAL");
        }
        for (int from=0;from+10<=cards.size();from+=10) {
            assertThat(cards.subList(from,from+10)).filteredOn(c -> "EXPLORE".equals(c.selection().get("requestedType").asString()))
                    .hasSize(3);
        }
    }

    @Test
    void twentyFiveCardsKeepSevenToThreePlacementAndDiversity() throws Exception {
        release(PRODUCTS,PRODUCTS);
        var cards=supply(new Deck(),25);
        assertThat(cards).hasSize(25);
        assertPlacement(cards);
        for (int i=0;i<cards.size();i++) {
            var s=cards.get(i).selection();
            assertThat(s.get("actualType")).isEqualTo(s.get("requestedType"));
            // 후보가 충분하므로 제한을 완화하지 않는다. 실제 이력으로도 다시 센다.
            assertThat(s.get("relaxationLevel").asInt()).as("%d번째",i+1).isZero();
            var window=cards.subList(Math.max(0,i-9),i+1).stream().map(Shown::selection).toList();
            assertThat(window.stream().filter(p -> p.get("homeCategoryId").equals(s.get("homeCategoryId"))).count()).isLessThanOrEqualTo(4);
            assertThat(window.stream().filter(p -> p.get("subcategoryId").equals(s.get("subcategoryId"))).count()).isLessThanOrEqualTo(2);
            if (i>0) assertThat(cards.get(i-1).selection().get("subcategoryId")).isNotEqualTo(s.get("subcategoryId"));
        }
    }

    @Test
    void explorationFallsBackToPersonalAfterPopularCandidatesRunOut() throws Exception {
        release(PRODUCTS,2);
        var cards=supply(new Deck(),21);
        assertPlacement(cards);
        var explore=cards.stream().map(Shown::selection).filter(s -> "EXPLORE".equals(s.get("requestedType").asString())).toList();
        assertThat(explore).hasSize(6);
        assertThat(explore).filteredOn(s -> "EXPLORE".equals(s.get("actualType").asString())).hasSizeLessThanOrEqualTo(2);
        assertThat(explore).filteredOn(s -> "PERSONAL".equals(s.get("actualType").asString())).isNotEmpty()
                .allSatisfy(s -> assertThat(s.get("selectionReason").asString()).isEqualTo("PERSONALIZED_FALLBACK"));
    }

    @Test
    void metricsAreScrapedWithoutUserSessionOrProductIdentifiers() throws Exception {
        release(PRODUCTS,PRODUCTS);
        var deck=new Deck();
        deck.confirmOne();
        idle();
        activity.rebuild(deck.user,0);
        assertThatThrownBy(() -> activity.rebuild(deck.user,99)).isInstanceOf(IllegalStateException.class);

        String body=HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://localhost:"+port+"/actuator/prometheus")).build(),HttpResponse.BodyHandlers.ofString()).body();
        var lines=body.lines().filter(l -> l.startsWith("preference_")).toList();
        for (String name : List.of(
                "preference_recommendation_calculation_seconds_bucket{mode=\"personal\",outcome=\"success\",trigger=\"background\",le=\"0.1\"}",
                "preference_recommendation_publication_seconds_count{mode=\"personal\",trigger=\"background\"}",
                "preference_recommendation_action_publication_seconds_count",
                "preference_activity_aggregation_seconds_count{outcome=\"success\",type=\"rebuild\"}",
                "preference_activity_aggregation_seconds_count{outcome=\"failure\",type=\"rebuild\"}",
                "preference_activity_aggregation_seconds_count{outcome=\"success\",type=\"refresh\"}",
                "preference_recommendation_failures_total{reason=\"timeout\",trigger=\"background\"}",
                "preference_recommendation_retries_total{reason=\"transient\"}",
                "preference_recommendation_discarded_total{trigger=\"background\"}",
                "preference_recommendation_abandoned_total{reason=\"rejected\"}")) {
            assertThat(lines).as(name).anyMatch(l -> l.startsWith(name));
        }
        var allowed=Set.of("trigger","mode","outcome","reason","type");
        assertThat(registry.getMeters()).filteredOn(m -> m.getId().getName().startsWith("preference.")).isNotEmpty()
                .allSatisfy(m -> assertThat(m.getId().getTags()).allSatisfy(t -> assertThat(allowed).contains(t.getKey())));
        assertThat(lines).noneMatch(l -> l.contains(deck.user) || l.contains(deck.session) || l.contains("p1"));
    }
}
