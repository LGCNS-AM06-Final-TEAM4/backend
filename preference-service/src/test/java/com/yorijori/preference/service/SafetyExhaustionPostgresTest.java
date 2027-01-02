package com.yorijori.preference.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.preference.client.CatalogReader;
import com.yorijori.preference.client.CatalogSnapshotApi;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.erdtman.jcs.JsonCanonicalizer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 마지막 카드의 안전 접수 뒤 실제로 소진된 탐색을 끝내는 흐름. 추천판 동기화와 HTTP는 실제 경로를 쓰고 Catalog 응답만 대역이다. */
@SpringBootTest(properties = {"spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.data.redis.password=test-only", "management.health.redis.enabled=false", "INTERNAL_API_KEY=test-only",
        "preference.snapshot.enabled=true", "preference.snapshot.initial-delay-ms=3600000",
        "preference.home.approved-dictionary=d1", "preference.home.approved-safety-metadata=v1"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class SafetyExhaustionPostgresTest {
    private static final String SCOPE = "/home/sessions/current/scope";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @Autowired CatalogReplicaRepository replicas;
    @Autowired IngredientRemapService ingredients;
    @Autowired CatalogReader reader;
    @Autowired CatalogIndex index;
    @Autowired RecommendationQueue queue;
    @Autowired ActivityService activity;
    @MockitoBean CatalogSnapshotApi api;
    @TempDir Path temp;
    private CatalogSync sync;
    private String digest;
    private String user;
    private String session;
    private String generation;
    private JsonNode last;

    private record Reply(int status, JsonNode body) {
        JsonNode data() { return body.path("data"); }
        String outcome() { return status + " " + body.at("/error/code").asString("-"); }
    }

    @BeforeEach
    void setUp() throws Exception {
        db.execute("TRUNCATE preference.product_attribute_snapshot,preference.attribute_definition_snapshot,"
                + "preference.product_snapshot,preference.catalog_replica_state CASCADE");
        var path = Files.writeString(temp.resolve("attrs.json"),
                "[{\"id\":11,\"scope\":\"food\",\"kind\":\"taste\",\"value\":\"sweet\",\"match_eligible\":true}]");
        digest = CatalogVerifier.sha256(Files.readAllBytes(path));
        index.publish(null);
        sync = new CatalogSync(reader, new CatalogVerifier(json, "d1", "v1", path.toString(), digest),
                replicas, index, ingredients, json);
        doAnswer(call -> {
            var out = json.createObjectNode();
            out.putArray("missingProductIds");
            var rows = out.putArray("items");
            for (String id : call.<CatalogSnapshotApi.DisplayRequest>getArgument(1).productIds()) {
                rows.addObject().put("productId", id).put("productVersion", "3").put("name", id)
                        .put("saleStatus", "ON_SALE").put("imageVersion", "i").put("imageUrl", "i.jpg")
                        .putObject("price").put("currency", "KRW").put("amount", 900);
            }
            return ApiResponse.ok(out);
        }).when(api).display(any(), any());
        user = UUID.randomUUID().toString();
        db.update("INSERT INTO preference.user_preference(user_id,confirmed_like_count,personalization_unlocked)"
                + " VALUES (?,10,true)", user);
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                    household_size_band,cooking_frequency,allergy_selection_status,completed_at)
                VALUES (?,'v1','[]','[]','THREE_FOUR','WEEKLY_3_5','NONE',now())
                """, user);
    }

    @AfterEach
    void idle() {
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(queue::idle);
    }

    @ParameterizedTest
    @ValueSource(strings = {"POPULAR", "PERSONAL"})
    void exhaustedSafetyEndsExplorationAndKeepsReceipt(String mode) throws Exception {
        publish("r1", "a1", "a2", "a3");
        String safety = stageOnLast(mode, null, 3);
        String before = actions();
        String revision = revision();
        // 027의 진짜 소진 계약과 안전 접수 중 행동 차단은 그대로다.
        assertThat(advance(safety).outcome()).isEqualTo("409 NO_NEXT_CARD");
        assertThat(swipe(last, "UP").outcome()).isEqualTo("409 SAFETY_ADVANCE_REQUIRED");
        assertThat(http("POST", "/home/swipes/undo", command().put("cardToken", last.get("cardToken").asString())
                .put("pendingActionId", pending())).outcome()).isEqualTo("409 SAFETY_ADVANCE_REQUIRED");
        var summary = http("GET", "/home/daily-summary", null);
        if (mode.equals("PERSONAL")) {
            assertThat(summary.outcome()).isEqualTo("200 -");
            assertThat(summary.data().path("viewedCount").asInt()).isEqualTo(3);
            assertThat(http("GET", "/home/daily-summary", null).data()).isEqualTo(summary.data());
        } else {
            assertThat(summary.outcome()).isEqualTo("503 CARDS_NOT_READY");
        }
        assertThat(actions()).isEqualTo(before);
        assertThat(revision()).isEqualTo(revision);
        // 같은 범위의 재개는 접수를 그대로 돌려준다.
        var resumed = http("PUT", SCOPE, command().put("mode", mode));
        assertThat(resumed.data().at("/stagedSafety/safetyActionId").asString()).isEqualTo(safety);
        assertThat(actions()).isEqualTo(before);
        assertThat(excluded()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CATEGORY", "RESTART", "NEW_SESSION", "PERSONAL_TO_POPULAR"})
    void exhaustedSafetyIsSettledOnceWhenMoving(String move) throws Exception {
        boolean personal = move.equals("PERSONAL_TO_POPULAR");
        if (personal) publish("r1", "a1", "a2", "a3");
        else publish("r1", "a1", "a2", "a3", "b1", "b2");
        String safety = stageOnLast(personal ? "PERSONAL" : "POPULAR", personal ? null : "A", 3);
        String previous = pending();
        long likes = likes();
        long events = events();
        var body = move.equals("NEW_SESSION") ? fresh() : command();
        body.put("mode", "POPULAR");
        if (move.equals("CATEGORY") || move.equals("NEW_SESSION")) body.put("categoryId", "B");
        if (move.equals("RESTART")) body.put("categoryId", "A").put("restart", true);

        var moved = http("PUT", SCOPE, body);
        assertThat(moved.outcome()).isEqualTo("200 -");
        assertThat(moved.data().path("confirmedActionId").asString()).isEqualTo(previous);
        assertThat(moved.data().path("pendingActionId").asString()).isEqualTo(safety);
        assertThat(moved.data().path("stagedSafety").isNull()).isTrue();
        assertThat(moved.data().path("cards").size()).isEqualTo(2);
        assertThat(moved.data().path("cards").valueStream().map(c -> c.path("productId").asString()))
                .doesNotContain(last.path("productId").asString());
        // 같은 명령을 다시 보내도 확정과 집계는 한 번이다.
        idle();
        assertThat(http("PUT", SCOPE, body).data()).isEqualTo(moved.data());
        assertThat(likes()).isEqualTo(likes + 1);
        assertThat(events()).isEqualTo(events + 1);
        assertThat(status(previous)).isEqualTo("CONFIRMED");
        assertThat(status(safety)).isEqualTo("PENDING");
        assertThat(excluded()).isEqualTo(1);
        // a 두 장의 LIKE만 일별 집계에 한 번씩 들어가고, 원본에서 다시 만들어도 같다.
        assertThat(dailyLikes()).isEqualTo(2);
        activity.rebuild(user, 0);
        assertThat(dailyLikes()).isEqualTo(2);

        follow(moved);
        assertThat(advance(safety).outcome()).isEqualTo("409 STALE_SCOPE");
        var card = cards().data().at("/cards/0");
        assertThat(show(card).outcome()).isEqualTo("200 -");
        idle();
        cards();
        idle();
        var swiped = swipe(card, "RIGHT");
        assertThat(swiped.data().path("confirmedActionId").asString()).isEqualTo(safety);
        assertThat(status(safety)).isEqualTo("CONFIRMED");
        assertThat(likes()).isEqualTo(likes + 1);
        assertThat(events()).isEqualTo(events + 2);
        assertThat(cannotEatCount()).isEqualTo(1);
    }

    @Test
    void onlyCardWithoutPreviousPendingCanMove() throws Exception {
        publish("r1", "a1", "b1", "b2");
        String safety = stageOnLast("POPULAR", "A", 1);
        long likes = likes();
        var moved = http("PUT", SCOPE, command().put("mode", "POPULAR").put("categoryId", "B"));
        assertThat(moved.outcome()).isEqualTo("200 -");
        assertThat(moved.data().path("confirmedActionId").isNull()).isTrue();
        assertThat(moved.data().path("pendingActionId").asString()).isEqualTo(safety);
        assertThat(likes()).isEqualTo(likes);
        assertThat(events()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void emptyTargetKeepsBothReceiptsUntilCardArrives(boolean create) throws Exception {
        publish("r1", "a1", "a2", "a3", "b1", "b2");
        String safety = stageOnLast("POPULAR", "A", 3);
        String previous = pending();
        String before = actions();
        var moved = http("PUT", SCOPE, (create ? fresh() : command()).put("mode", "POPULAR").put("categoryId", "C"));
        assertThat(moved.outcome()).isEqualTo("200 -");
        assertThat(moved.data().at("/stagedSafety/safetyActionId").asString()).isEqualTo(safety);
        assertThat(moved.data().path("confirmedActionId").isNull()).isTrue();
        assertThat(actions()).isEqualTo(before);
        follow(moved);
        var page = cards();
        assertThat(page.data().path("exhausted").asBoolean()).isTrue();
        assertThat(page.data().at("/stagedSafety/safetyActionId").asString()).isEqualTo(safety);
        assertThat(advance(safety).outcome()).isEqualTo("409 NO_NEXT_CARD");
        assertThat(actions()).isEqualTo(before);

        // 옮긴 범위에 카드가 생기면 기존 012·027 순서로 접수를 마친다.
        publish("r2", "a1", "a2", "a3", "b1", "b2", "c1");
        idle();
        cards();
        idle();
        var waiting = cards();
        assertThat(waiting.data().path("exhausted").asBoolean()).isFalse();
        assertThat(waiting.data().path("cards").isEmpty()).isTrue();
        var done = advance(safety);
        assertThat(done.outcome()).isEqualTo("200 -");
        assertThat(done.data().path("confirmedActionId").asString()).isEqualTo(previous);
        assertThat(done.data().path("pendingActionId").asString()).isEqualTo(safety);
        idle();
        var card = cards().data().at("/cards/0");
        assertThat(card.path("productId").asString()).isEqualTo("c1");
        assertThat(show(card).outcome()).isEqualTo("200 -");
    }

    @Test
    void emptyTargetCanMoveAgain() throws Exception {
        publish("r1", "a1", "a2", "a3", "b1", "b2");
        String safety = stageOnLast("POPULAR", "A", 3);
        String previous = pending();
        follow(http("PUT", SCOPE, command().put("mode", "POPULAR").put("categoryId", "C")));
        var moved = http("PUT", SCOPE, command().put("mode", "POPULAR").put("categoryId", "B"));
        assertThat(moved.outcome()).isEqualTo("200 -");
        assertThat(moved.data().path("confirmedActionId").asString()).isEqualTo(previous);
        assertThat(moved.data().path("pendingActionId").asString()).isEqualTo(safety);
    }

    @Test
    void availableOrUnconfirmedNextCardStillNeedsAdvance() throws Exception {
        publish("r1", "a1", "a2", "a3", "a4", "b1", "b2");
        open("POPULAR", "A");
        var first = walkToLast(1);
        // 예약 카드만 품절이고 다른 후보가 남았다.
        db.update("UPDATE preference.product_snapshot SET is_sold_out=true WHERE product_id<>? AND product_id IN ('a1','a2')",
                first.path("productId").asString());
        String safety = feedback(first).data().path("safetyActionId").asString();
        assertThat(safety).isNotBlank();
        idle();
        cards();
        idle();
        assertBlocked();
        var done = advance(safety);
        assertThat(done.outcome()).isEqualTo("200 -");
        assertThat(done.data().path("pendingActionId").asString()).isEqualTo(safety);
    }

    @Test
    void staleExhaustionIsNotTreatedAsEnd() throws Exception {
        publish("r1", "a1", "a2", "a3");
        stageOnLast("PERSONAL", null, 3);
        // 재계산 대기, 안전 판 변경은 모두 확정된 소진이 아니다.
        db.update("UPDATE preference.swipe_session SET navigation_state=navigation_state||'{\"refreshTail\":true}'"
                + " WHERE user_id=? AND status='ACTIVE'", user);
        assertBlocked();
        db.update("UPDATE preference.swipe_session SET navigation_state=navigation_state-'refreshTail'"
                + " WHERE user_id=? AND status='ACTIVE'", user);
        db.update("UPDATE preference.user_preference SET constraint_version=constraint_version+1 WHERE user_id=?", user);
        assertBlocked();
    }

    @Test
    void supplyFailureDoesNotSettleReceipt() throws Exception {
        publish("r1", "a1", "a2", "a3", "b1", "b2");
        String safety = stageOnLast("POPULAR", "A", 3);
        String before = actions();
        String revision = revision();
        var body = command().put("mode", "POPULAR").put("categoryId", "B");
        doThrow(new IllegalStateException("down")).when(api).display(any(), any());
        assertThat(http("PUT", SCOPE, body).status()).isGreaterThanOrEqualTo(500);
        assertThat(actions()).isEqualTo(before);
        assertThat(revision()).isEqualTo(revision);
        assertThat(status(safety)).isEqualTo("STAGED_SAFETY");
    }

    @Test
    void concurrentNewSessionsConfirmPreviousActionOnce() throws Exception {
        publish("r1", "a1", "a2", "a3", "b1", "b2");
        String safety = stageOnLast("POPULAR", "A", 3);
        long likes = likes();
        long events = events();
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Reply> task = () -> {
                start.await();
                return http("PUT", SCOPE, fresh().put("mode", "POPULAR").put("categoryId", "B"));
            };
            var replies = List.of(pool.submit(task), pool.submit(task));
            start.countDown();
            List<String> outcomes = new ArrayList<>();
            for (var reply : replies) outcomes.add(reply.get(30, TimeUnit.SECONDS).outcome());
            assertThat(outcomes).contains("200 -").isSubsetOf("200 -", "409 STALE_REVISION");
        } finally {
            pool.shutdownNow();
        }
        assertThat(likes()).isEqualTo(likes + 1);
        assertThat(events()).isEqualTo(events + 1);
        assertThat(status(safety)).isEqualTo("PENDING");
    }

    private void assertBlocked() throws Exception {
        String before = actions();
        assertThat(http("GET", "/home/daily-summary", null).outcome()).isEqualTo("503 CARDS_NOT_READY");
        assertThat(http("PUT", SCOPE, command().put("mode", "POPULAR").put("categoryId", "B")).outcome())
                .isEqualTo("409 SAFETY_ADVANCE_REQUIRED");
        assertThat(http("PUT", SCOPE, fresh().put("mode", "POPULAR")).outcome())
                .isEqualTo("409 SAFETY_ADVANCE_REQUIRED");
        assertThat(actions()).isEqualTo(before);
    }

    /** total장뿐인 범위의 마지막 카드에서 못 먹어요를 보내고 012로 소진을 확정한다. */
    private String stageOnLast(String mode, String category, int total) throws Exception {
        open(mode, category);
        last = walkToLast(total);
        var staged = feedback(last);
        assertThat(staged.status()).isEqualTo(202);
        assertThat(staged.data().path("actionStatus").asString()).isEqualTo("STAGED_SAFETY");
        assertThat(staged.data().path("exhausted").asBoolean()).isFalse();
        idle();
        var page = cards();
        assertThat(page.data().path("exhausted").asBoolean()).isTrue();
        assertThat(page.data().path("cards").isEmpty()).isTrue();
        idle();
        return staged.data().path("safetyActionId").asString();
    }

    private JsonNode walkToLast(int total) throws Exception {
        for (int i = 1; ; i++) {
            idle();
            var card = cards().data().at("/cards/0");
            assertThat(show(card).outcome()).isEqualTo("200 -");
            idle();
            if (i == total) return card;
            cards();
            idle();
            assertThat(swipe(card, "RIGHT").outcome()).isEqualTo("200 -");
        }
    }

    /** 상품 ID의 첫 글자를 대문자로 바꾼 값이 카테고리다. I05 응답을 실제로 동기화하고 검증한다. */
    private void publish(String version, String... ids) throws Exception {
        var items = Stream.of(ids).map(this::item).toList();
        String hash = CatalogVerifier.sha256(new JsonCanonicalizer(json.writeValueAsString(items)).getEncodedUTF8());
        var page = json.createObjectNode().put("status", "AVAILABLE").put("catalogVersion", version).putNull("nextCursor");
        page.putObject("manifest").put("dictionaryVersion", "d1").put("dictionaryContentSha256", digest)
                .put("mappingVersion", "home-category-v1.0").put("popularityVersion", "raw").put("itemCount", items.size())
                .put("manifestHash", hash).put("ingredientReleaseVersion", "ingredient-" + "1".repeat(64));
        page.set("items", json.valueToTree(items));
        var copies = json.createObjectNode().put("hasNext", false);
        var rows = copies.putArray("items");
        for (String id : ids) {
            rows.add(json.readTree("""
                    {"productId":"%s","name":"%s","price":1000,"discountPrice":900,"soldOut":false,"saleStatus":"ON_SALE",
                     "catalogVersion":"raw","sourceRevision":"3","deletedAt":null,"reviewCount":8,"rating":4,"ingredients":[]}
                    """.formatted(id, id)));
        }
        doReturn(ApiResponse.ok(copies)).when(api).copies(any(), any());
        doAnswer(call -> version.equals(call.<Map<String, String>>getArgument(1).get("knownVersion"))
                ? ApiResponse.ok(json.createObjectNode().put("status", "UNCHANGED").put("catalogVersion", version)
                        .put("manifestHash", hash))
                : ApiResponse.ok(page)).when(api).snapshot(any(), any());
        sync.refresh();
        assertThat(index.current().state().version()).isEqualTo(version);
    }

    private JsonNode item(String id) {
        String category = id.substring(0, 1).toUpperCase();
        var item = json.createObjectNode().put("productId", id).put("productVersion", "3").put("recommendable", true)
                .put("saleStatus", "ON_SALE").put("categoryId", category).put("homeCategoryId", category)
                .put("categoryName", category).put("subcategoryId", "sub-" + id).put("departmentId", "34")
                .put("productTypeId", "pt1").put("popularityScore", 50).put("safetyMetadataVersion", "v1")
                .put("safetyInfoStatus", "COMPLETE").put("ingredientInfoStatus", "COMPLETE");
        item.putObject("price").put("amount", 900).put("currency", "KRW");
        item.putArray("attributeIds").add("11");
        item.putArray("ingredientIds");
        item.putArray("allergenIds").add("EGG");
        item.putArray("allergens").addObject().put("allergenCode", "EGG").put("relationType", "CONTAINS")
                .put("verificationStatus", "VERIFIED");
        return item;
    }

    private Reply http(String method, String path, ObjectNode body) throws Exception {
        var request = request(HttpMethod.valueOf(method), "/api/v1" + path).header("X-User-Id", user);
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(body.toString());
        var response = mvc.perform(request).andReturn().getResponse();
        return new Reply(response.getStatus(), json.readTree(response.getContentAsByteArray()));
    }

    private void open(String mode, String category) throws Exception {
        var body = fresh().put("mode", mode);
        if (category != null) body.put("categoryId", category);
        follow(http("PUT", SCOPE, body));
    }

    private void follow(Reply reply) {
        assertThat(reply.outcome()).isEqualTo("200 -");
        session = reply.data().path("sessionId").asString();
        generation = reply.data().path("scopeGeneration").asString();
    }

    private ObjectNode fresh() {
        return json.createObjectNode().put("commandId", UUID.randomUUID().toString());
    }

    private ObjectNode command() {
        return fresh().put("sessionId", session).put("scopeGeneration", generation).put("epoch", "0")
                .put("expectedAuthorityRevision", revision());
    }

    private Reply cards() throws Exception {
        return http("GET", "/home/cards?sessionId=" + session + "&scopeGeneration=" + generation, null);
    }

    private Reply show(JsonNode card) throws Exception {
        return http("POST", "/home/impressions", fresh().put("sessionId", session).put("scopeGeneration", generation)
                .put("epoch", "0").put("cardToken", card.path("cardToken").asString())
                .put("clientVisibleAt", "2027-01-02T00:00:00Z"));
    }

    private ObjectNode on(JsonNode card) {
        return command().put("cardToken", card.path("cardToken").asString())
                .put("productId", card.path("productId").asString());
    }

    private Reply swipe(JsonNode card, String direction) throws Exception {
        return http("POST", "/home/swipes", on(card).put("direction", direction));
    }

    private Reply feedback(JsonNode card) throws Exception {
        return http("POST", "/home/dislike-feedbacks", on(card).put("reason", "CANNOT_EAT"));
    }

    private Reply advance(String safety) throws Exception {
        return http("POST", "/home/sessions/current/advance", command().put("safetyActionId", safety));
    }

    private String revision() {
        return db.queryForObject("SELECT authority_revision FROM preference.user_preference WHERE user_id=?",
                String.class, user);
    }

    private long likes() {
        return db.queryForObject("SELECT confirmed_like_count FROM preference.user_preference WHERE user_id=?",
                Long.class, user);
    }

    private long events() {
        return db.queryForObject("SELECT count(*) FROM preference.swipe_action WHERE user_id=? AND status='CONFIRMED'",
                Long.class, user);
    }

    private long cannotEatCount() {
        return db.queryForObject("SELECT count(*) FROM preference.swipe_action WHERE user_id=? AND action_type='CANNOT_EAT'",
                Long.class, user);
    }

    private long dailyLikes() {
        return db.queryForObject("SELECT sum((bucket_payload->>'likeCount')::int) FROM preference.general_activity_day"
                + " WHERE user_id=?", Long.class, user);
    }

    private long excluded() {
        return db.queryForObject("""
                SELECT count(*) FROM preference.user_constraint
                 WHERE user_id=? AND source_type='SWIPE' AND status='ACTIVE'
                """, Long.class, user);
    }

    private String pending() {
        return db.queryForObject("SELECT action_id FROM preference.swipe_action WHERE user_id=? AND status='PENDING'",
                String.class, user);
    }

    private String status(String action) {
        return db.queryForObject("SELECT status FROM preference.swipe_action WHERE action_id=?", String.class, action);
    }

    private String actions() {
        return db.queryForList("SELECT action_id||':'||status FROM preference.swipe_action WHERE user_id=? ORDER BY 1",
                String.class, user).toString();
    }
}
