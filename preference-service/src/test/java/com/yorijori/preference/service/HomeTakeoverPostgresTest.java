package com.yorijori.preference.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.when;

import com.yorijori.common.response.ApiResponse;
import com.yorijori.preference.client.CatalogReader;
import com.yorijori.preference.client.CatalogSnapshotApi;
import com.yorijori.preference.dto.ProductChangedEvent;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.repository.ProductChangeRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.erdtman.jcs.JsonCanonicalizer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** PREF-011 인계와 기준 상품 복귀에서 현재 카드가 부적격이 된 경우를 실제 PostgreSQL로 확인한다. 상품서비스 응답은 대역이다. */
@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "events.enabled=false", "preference.snapshot.enabled=true", "preference.snapshot.initial-delay-ms=3600000",
        "preference.snapshot.restore-initial-delay-ms=3600000",
        "preference.home.approved-dictionary=d1", "preference.home.approved-safety-metadata=v1", "INTERNAL_API_KEY=test-only",
        "spring.cloud.config.enabled=false", "eureka.client.enabled=false", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false"})
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class HomeTakeoverPostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");

    private static final String SCOPE = "/sessions/current/scope";

    private record Product(String id, long revision, boolean soldOut, String allergen) {
        Product next() { return new Product(id, revision + 1, soldOut, allergen); }
        Product sold() { return new Product(id, revision + 1, true, allergen); }
    }

    private record Reply(int status, String code, JsonNode data) {}

    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @Autowired MockMvc mvc;
    @Autowired TransactionTemplate tx;
    @Autowired CatalogReader reader;
    @Autowired CatalogReplicaRepository replicas;
    @Autowired ProductChangeRepository changes;
    @Autowired IngredientRemapService ingredients;
    @Autowired CatalogIndex index;
    @Autowired HomeRepository home;
    @Autowired RecommendationQueue queue;
    @MockitoBean CatalogSnapshotApi api;
    @TempDir Path temp;

    private final Map<String, Product> catalog = new TreeMap<>();
    private CatalogSync sync;
    private String digest;
    private String user;
    private String mode = "POPULAR";
    private Runnable duringDisplay = () -> {};

    @BeforeEach
    void prepare() throws Exception {
        db.execute("TRUNCATE preference.product_attribute_snapshot,preference.attribute_definition_snapshot,"
                + "preference.product_snapshot,preference.catalog_replica_state CASCADE");
        var dictionary = Files.writeString(temp.resolve("attrs.json"),
                "[{\"id\":11,\"scope\":\"food\",\"kind\":\"taste\",\"value\":\"sweet\",\"match_eligible\":true}]");
        digest = CatalogVerifier.sha256(Files.readAllBytes(dictionary));
        index.publish(null);
        sync = new CatalogSync(reader, new CatalogVerifier(json, "d1", "v1", dictionary.toString(), digest), replicas,
                index, ingredients, json);
        for (int i = 1; i <= 6; i++) put(new Product("0" + i, 1, false, i <= 3 ? "MILK" : "EGG"));
        when(api.copies(any(), anyMap())).thenAnswer(call -> {
            var page = json.createObjectNode().put("hasNext", false);
            var rows = page.putArray("items");
            catalog.values().forEach(p -> rows.add(copy(p)));
            return ApiResponse.ok(page);
        });
        when(api.display(any(), any())).thenAnswer(call -> {
            duringDisplay.run();
            var page = json.createObjectNode();
            var missing = page.putArray("missingProductIds");
            var rows = page.putArray("items");
            for (String id : call.<CatalogSnapshotApi.DisplayRequest>getArgument(1).productIds()) {
                var p = catalog.get(id);
                if (p == null) missing.add(id);
                else rows.addObject().put("productId", id).put("productVersion", Long.toString(p.revision()))
                        .put("name", "상품" + id).put("saleStatus", p.soldOut() ? "SOLD_OUT" : "ON_SALE")
                        .put("imageVersion", "img").put("imageUrl", "img.jpg")
                        .putObject("price").put("currency", "KRW").put("amount", 900);
            }
            return ApiResponse.ok(page);
        });
        release("rec-a");
        user = UUID.randomUUID().toString();
        db.update("INSERT INTO preference.user_preference(user_id,confirmed_like_count,personalization_unlocked) VALUES (?,10,true)", user);
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                    allergy_selection_status,completed_at) VALUES (?,'v1','[]','[]','NONE',now())
                """, user);
    }

    @AfterEach
    void settle() {
        await().atMost(Duration.ofSeconds(10)).until(queue::idle);
    }

    // ---- 인계 복구

    @ParameterizedTest
    @CsvSource({"POPULAR,RELEASE", "PERSONAL,RELEASE", "POPULAR,SOLD_OUT", "PERSONAL,SOLD_OUT",
            "POPULAR,DELETED", "PERSONAL,DELETED"})
    void takeoverReplacesBlockedCurrentCard(String mode, String cause) throws Exception {
        this.mode = mode;
        var opened = withPending();
        String current = shown(opened).get(0);
        String pending = opened.get("pendingActionId").asString();
        String seen = exposures();
        long revision = home.state(user).revision();
        long position = position();
        block(current, cause);

        var command = same(opened).put("takeover", true);
        var taken = ok(SCOPE, command);

        assertThat(shown(taken)).hasSize(2).doesNotContain("01", current);
        assertThat(taken.get("exhausted").asBoolean()).isFalse();
        assertThat(taken.get("sessionId")).isEqualTo(opened.get("sessionId"));
        assertThat(taken.get("scopeGeneration")).isEqualTo(opened.get("scopeGeneration"));
        assertThat(taken.get("authorityRevision").asString()).isEqualTo(Long.toString(revision + 1));
        // 같은 범위의 인계는 이전 행동을 확정하거나 취소하지 않고, 노출 이력과 순번도 바꾸지 않는다.
        assertThat(taken.get("pendingActionId").asString()).isEqualTo(pending);
        assertThat(taken.get("confirmedActionId").isNull()).isTrue();
        assertThat(action(pending)).isEqualTo("PENDING");
        assertThat(exposures()).isEqualTo(seen);
        assertThat(position()).isEqualTo(position);
        // 응답을 잃고 다시 보내도 같은 결과다.
        assertThat(ok(SCOPE, command)).isEqualTo(taken);
        // 이전 화면의 토큰은 쓸 수 없고, 새 화면은 이어서 표시하고 넘길 수 있다.
        expect(post("/impressions", impression(opened)), 409, "STALE_EXPOSURE");
        assertThat(shown(get(opened)).subList(0, 2)).isEqualTo(shown(taken));
        ok("/impressions", impression(taken));
        // 되돌릴 위치였던 카드가 교체됐으므로 Pending은 되돌리지 못하고 다음 행동에서 확정된다.
        var undo = scoped(taken).put("expectedAuthorityRevision", Long.toString(home.state(user).revision()))
                .put("cardToken", taken.at("/cards/0/cardToken").asString()).put("pendingActionId", pending);
        expect(post("/swipes/undo", undo), 409, "RESTORE_NOT_ALLOWED");
        var swiped = post("/swipes", swipe(taken, "UP"));
        assertThat(swiped.status()).isEqualTo(200);
        assertThat(swiped.data().get("confirmedActionId").asString()).isEqualTo(pending);
        assertThat(action(pending)).isEqualTo("CONFIRMED");
    }

    @Test
    void takeoverKeepsEligibleCardWithoutNewSupply() throws Exception {
        var opened = withPending();
        duringDisplay = () -> { throw new AssertionError("유효한 카드는 다시 공급하지 않는다"); };
        var taken = ok(SCOPE, same(opened).put("takeover", true));
        assertThat(shown(taken)).isEqualTo(shown(opened));
        assertThat(taken.get("snapshotVersion")).isEqualTo(opened.get("snapshotVersion"));
        assertThat(taken.at("/cards/0/cardToken")).isNotEqualTo(opened.at("/cards/0/cardToken"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"POPULAR", "PERSONAL"})
    void takeoverReportsExhaustionOnlyWhenNoCandidateRemains(String mode) throws Exception {
        this.mode = mode;
        var opened = withPending();
        String pending = opened.get("pendingActionId").asString();
        for (String id : List.copyOf(catalog.keySet())) block(id, "SOLD_OUT");
        var taken = ok(SCOPE, same(opened).put("takeover", true));
        assertThat(taken.get("exhausted").asBoolean()).isTrue();
        assertThat(taken.get("cards").isEmpty()).isTrue();
        assertThat(taken.get("guideClaims").isEmpty()).isTrue();
        assertThat(taken.get("pendingActionId").asString()).isEqualTo(pending);
        assertThat(action(pending)).isEqualTo("PENDING");
    }

    /** 대체 후보를 아직 확인할 수 없으면 소진이 아니라 재시도다. 준비되면 같은 명령이 성공한다. */
    @ParameterizedTest
    @CsvSource({"POPULAR,INDEX", "PERSONAL,INDEX", "POPULAR,DISPLAY", "PERSONAL,DISPLAY", "POPULAR,RECHECK", "PERSONAL,RECHECK"})
    void takeoverWaitsWhileReplacementIsNotReady(String mode, String cause) throws Exception {
        this.mode = mode;
        var opened = withPending();
        block(shown(opened).get(0), "SOLD_OUT");
        var view = index.current();
        switch (cause) {
            case "INDEX" -> index.publish(null);
            case "DISPLAY" -> duringDisplay = () -> { throw new IllegalStateException("상품서비스 지연"); };
            // 나머지 상품은 팔고 있지만 새 판이 아직 추천판에 반영되지 않았다.
            default -> {
                for (var p : List.copyOf(catalog.values())) if (!p.soldOut()) event("UPDATED", put(p.next()));
            }
        }
        String before = state();
        var command = same(opened).put("takeover", true);
        expect(post(SCOPE, command), 503, "CARDS_NOT_READY");
        assertThat(state()).isEqualTo(before);

        duringDisplay = () -> {};
        if ("INDEX".equals(cause)) index.publish(view);
        if ("RECHECK".equals(cause)) release("rec-b");
        assertThat(shown(ok(SCOPE, command))).isNotEmpty();
    }

    /** 소진을 확인한 추천판이 바뀌면 현재 카드가 없어도 새 판에서 후보를 찾는다. */
    @Test
    void takeoverRechecksExhaustionOfReplacedRelease() throws Exception {
        var opened = open();
        for (String id : List.copyOf(catalog.keySet())) block(id, "SOLD_OUT");
        var ended = ok(SCOPE, same(opened).put("takeover", true));
        assertThat(ended.get("exhausted").asBoolean()).isTrue();
        assertThat(ok(SCOPE, same(ended).put("takeover", true)).get("exhausted").asBoolean()).isTrue();
        put(new Product("07", 1, false, "EGG"));
        release("rec-b");
        var taken = ok(SCOPE, same(ended).put("takeover", true));
        assertThat(taken.get("exhausted").asBoolean()).isFalse();
        assertThat(shown(taken)).containsExactly("07");
    }

    @Test
    void takeoverReplacementObeysChangedConstraints() throws Exception {
        var opened = withPending();
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,
                    display_name,status,mapping_status,mapping_dictionary_version)
                VALUES (?,?,'DIRECT','ALLERGEN','MILK','milk','ACTIVE','MAPPED','ADR-0001-2026-12-18-FINAL')
                """, UUID.randomUUID().toString(), user);
        db.update("UPDATE preference.onboarding SET allergy_selection_status='SELECTED' WHERE user_id=?", user);
        db.update("UPDATE preference.user_preference SET constraint_version=constraint_version+1 WHERE user_id=?", user);
        var taken = ok(SCOPE, same(opened).put("takeover", true));
        // 01~03은 우유 상품이다.
        assertThat(shown(taken)).containsExactly("04", "05");
    }

    @Test
    void takeoverKeepsStagedSafetyInsteadOfReplacingItsSource() throws Exception {
        var opened = open();
        ok("/impressions", impression(opened));
        db.update("UPDATE preference.swipe_slot SET slot_state='PREPARING' WHERE session_id=? AND slot_no=2",
                opened.get("sessionId").asString());
        var feedback = swipe(opened, null).put("reason", "CANNOT_EAT");
        var staged = post("/dislike-feedbacks", feedback);
        assertThat(staged.data().get("actionStatus").asString()).isEqualTo("STAGED_SAFETY");
        await().atMost(Duration.ofSeconds(10)).until(queue::idle);
        var taken = ok(SCOPE, same(opened).put("takeover", true));
        assertThat(taken.at("/stagedSafety/safetyActionId")).isEqualTo(staged.data().get("safetyActionId"));
        assertThat(taken.get("cards").isEmpty()).isTrue();
        assertThat(taken.get("exhausted").asBoolean()).isFalse();
    }

    /**
     * 안전 접수가 남았는데 현재 카드 없이 소진으로 끝난 세션이다. 이 수정만으로는 생기지 않는 상태라 저장값으로 만든다.
     * 접수를 마무리하는 시점은 안전 접수 종료 규칙이 정하므로 여기서는 재시도에 갇히지 않고 접수와 제약이 남는지만 본다.
     */
    @Test
    void takeoverRechecksExhaustionLeftWithStagedSafety() throws Exception {
        var opened = open();
        ok("/impressions", impression(opened));
        db.update("UPDATE preference.swipe_slot SET slot_state='PREPARING' WHERE session_id=? AND slot_no=2",
                opened.get("sessionId").asString());
        var staged = post("/dislike-feedbacks", swipe(opened, null).put("reason", "CANNOT_EAT"));
        String safety = staged.data().get("safetyActionId").asString();
        await().atMost(Duration.ofSeconds(10)).until(queue::idle);
        db.update("""
                UPDATE preference.swipe_session SET navigation_state=navigation_state
                    ||'{"currentSlotNo":null,"nextSlotNo":null,"exhausted":true}'::jsonb WHERE user_id=? AND status='ACTIVE'
                """, user);
        var command = same(opened).put("takeover", true);
        var view = index.current();
        index.publish(null);
        String before = state();
        expect(post(SCOPE, command), 503, "CARDS_NOT_READY");
        assertThat(state()).isEqualTo(before);
        index.publish(view);

        var taken = ok(SCOPE, command);
        assertThat(ok(SCOPE, command)).isEqualTo(taken);
        assertThat(taken.get("exhausted").asBoolean()).isFalse();
        assertThat(currentProduct()).isNotEqualTo("01");
        assertThat(action(safety)).isIn("STAGED_SAFETY", "PENDING");
        assertThat(db.queryForObject("""
                SELECT count(*) FROM preference.user_constraint WHERE user_id=? AND source_action_id=? AND status='ACTIVE'
                """, Long.class, user, safety)).isEqualTo(1);
    }

    /** 표시하지 않은 안내 예약은 카드를 바꿔 인계해도 그대로 보류한다. */
    @Test
    void takeoverKeepsUnshownGuideReserved() throws Exception {
        home.unlockGuides(user);
        var opened = open();
        String token = opened.at("/guideClaims/0/claimToken").asString();
        String guides = guides();
        block("01", "SOLD_OUT");
        var taken = ok(SCOPE, same(opened).put("takeover", true));
        assertThat(shown(taken)).containsExactly("02", "03");
        assertThat(taken.get("guideClaims").isEmpty()).isTrue();
        assertThat(guides()).isEqualTo(guides).contains(token);
        assertThat(taken.at("/unlock/status").asString()).isEqualTo("UNLOCKED");
        assertThat(taken.at("/unlock/firstUnlockModalPending").asBoolean()).isTrue();
    }

    /** 대체 카드를 조회하는 동안 이전 화면이 PREF-012로 먼저 복구했다. 덮어쓰지 않고 재시도하게 한다. */
    @Test
    void takeoverDoesNotOverwriteConcurrentRecovery() throws Exception {
        var opened = withPending();
        block(shown(opened).get(0), "SOLD_OUT");
        var recovered = new ArrayList<JsonNode>();
        duringDisplay = () -> {
            duringDisplay = () -> {};
            try {
                recovered.add(get(opened));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        var command = same(opened).put("takeover", true);
        expect(post(SCOPE, command), 409, "STALE_REVISION");
        assertThat(recovered).hasSize(1);
        assertThat(shown(ok(SCOPE, command))).isEqualTo(shown(recovered.get(0)).subList(0, 2));
    }

    /** 인계가 아닌 재접속은 기존처럼 PREF-012가 복구한다. */
    @Test
    void plainResumeStillRecoversThroughCards() throws Exception {
        var opened = withPending();
        block(shown(opened).get(0), "SOLD_OUT");
        String before = state();
        var command = same(opened);
        expect(post(SCOPE, command), 503, "CARDS_NOT_READY");
        assertThat(state()).isEqualTo(before);
        var recovered = get(opened);
        assertThat(recovered.get("pendingActionId")).isEqualTo(opened.get("pendingActionId"));
        assertThat(shown(ok(SCOPE, command))).isEqualTo(shown(recovered).subList(0, 2));
    }

    // ---- 기준 상품 복귀

    @ParameterizedTest
    @CsvSource({"SOLD_OUT,false", "DELETED,false", "RELEASE_SOLD_OUT,false", "RELEASE,false", "CONSTRAINT,false", "SOLD_OUT,true"})
    void anchorEqualToBlockedCurrentCardIsUnavailable(String cause, boolean takeover) throws Exception {
        var list = listWithPending();
        String current = currentProduct();
        if ("CONSTRAINT".equals(cause)) {
            db.update("""
                    INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,display_name,status)
                    VALUES (?,?,'DIRECT','PRODUCT',?,'x','ACTIVE')
                    """, UUID.randomUUID().toString(), user, current);
        } else block(current, cause);
        String before = state();
        var command = anchor(list, current);
        if (takeover) command.put("takeover", true);
        for (int i = 0; i < 2; i++) {
            expect(post(SCOPE, command), 409, "ANCHOR_UNAVAILABLE");
            assertThat(state()).isEqualTo(before);
        }
        // 위치를 지켰으므로 처음부터 다시 볼 수 있다.
        assertThat(shown(ok(SCOPE, same(list).put("restart", true)))).isNotEmpty();
    }

    @Test
    void anchorWaitsWhileIndexIsNotReady() throws Exception {
        var list = listWithPending();
        String current = currentProduct();
        var view = index.current();
        index.publish(null);
        String before = state();
        var command = anchor(list, current);
        expect(post(SCOPE, command), 503, "CARDS_NOT_READY");
        assertThat(state()).isEqualTo(before);
        index.publish(view);
        assertThat(shown(ok(SCOPE, command)).get(0)).isEqualTo(current);
    }

    // ---- 호출

    private JsonNode open() throws Exception {
        return ok(SCOPE, fresh());
    }

    /** 01을 좋아요로 넘겨 Pending을 남기고, 다음 카드를 현재 카드로 표시한 상태. */
    private JsonNode withPending() throws Exception {
        var opened = open();
        assertThat(shown(opened).get(0)).isEqualTo("01");
        ok("/impressions", impression(opened));
        ok("/swipes", swipe(opened, "RIGHT"));
        await().atMost(Duration.ofSeconds(10)).until(queue::idle);
        get(opened);
        var moved = ok(SCOPE, same(opened));
        ok("/impressions", impression(moved));
        await().atMost(Duration.ofSeconds(10)).until(queue::idle);
        assertThat(moved.get("pendingActionId").isNull()).isFalse();
        return moved;
    }

    private JsonNode listWithPending() throws Exception {
        return ok(SCOPE, same(withPending()).put("view", "LIST"));
    }

    private void block(String id, String cause) throws Exception {
        switch (cause) {
            case "RELEASE" -> {
                // 현재 카드는 그대로 팔고 있고 다른 상품만 바뀐 새 추천판
                put(catalog.get("06").next());
                release("rec-b");
            }
            case "RELEASE_SOLD_OUT" -> {
                put(catalog.get(id).sold());
                release("rec-b");
            }
            case "SOLD_OUT" -> event("UPDATED", put(catalog.get(id).sold()));
            default -> event("DELETED", catalog.remove(id).next());
        }
    }

    private ObjectNode fresh() {
        return json.createObjectNode().put("commandId", UUID.randomUUID().toString()).put("mode", mode);
    }

    private ObjectNode scoped(JsonNode s) {
        return json.createObjectNode().put("commandId", UUID.randomUUID().toString())
                .put("sessionId", s.get("sessionId").asString())
                .put("scopeGeneration", s.get("scopeGeneration").asString()).put("epoch", s.get("epoch").asString());
    }

    private ObjectNode same(JsonNode s) {
        return scoped(s).put("mode", mode).put("expectedAuthorityRevision", Long.toString(home.state(user).revision()));
    }

    private ObjectNode anchor(JsonNode s, String product) {
        return same(s).put("anchorProductId", product).put("snapshotVersion", s.get("snapshotVersion").asString());
    }

    private ObjectNode impression(JsonNode s) {
        return scoped(s).put("cardToken", s.at("/cards/0/cardToken").asString()).put("clientVisibleAt", "2026-12-30T01:00:00Z");
    }

    private ObjectNode swipe(JsonNode s, String direction) {
        var body = scoped(s).put("expectedAuthorityRevision", Long.toString(home.state(user).revision()))
                .put("cardToken", s.at("/cards/0/cardToken").asString()).put("productId", shown(s).get(0));
        return direction == null ? body : body.put("direction", direction);
    }

    private JsonNode ok(String path, ObjectNode body) throws Exception {
        var reply = post(path, body);
        expect(reply, 200, "");
        return reply.data();
    }

    private Reply post(String path, ObjectNode body) throws Exception {
        return call(SCOPE.equals(path) ? HttpMethod.PUT : HttpMethod.POST, path, body);
    }

    private JsonNode get(JsonNode s) throws Exception {
        var reply = call(HttpMethod.GET, "/cards?sessionId=" + s.get("sessionId").asString()
                + "&scopeGeneration=" + s.get("scopeGeneration").asString(), null);
        expect(reply, 200, "");
        return reply.data();
    }

    private Reply call(HttpMethod method, String path, ObjectNode body) throws Exception {
        var request = MockMvcRequestBuilders.request(method, "/api/v1/home" + path).header("X-User-Id", user);
        if (body != null) request.contentType("application/json").content(body.toString());
        var response = mvc.perform(request).andReturn().getResponse();
        var tree = json.readTree(response.getContentAsByteArray());
        return new Reply(response.getStatus(), tree.at("/error/code").asString(""), tree.path("data"));
    }

    private void expect(Reply reply, int status, String code) {
        assertThat(reply.status() + " " + reply.code()).isEqualTo(status + " " + code);
    }

    private List<String> shown(JsonNode response) {
        var ids = new ArrayList<String>();
        response.get("cards").forEach(card -> ids.add(card.get("productId").asString()));
        return ids;
    }

    // ---- 저장 상태

    /** 인계가 실패하면 그대로여야 하는 세션 위치, 행동, 카드, 안내, 명령 기록. */
    private String state() {
        return db.queryForObject("""
                SELECT concat_ws('|',u.authority_revision,u.session_generation,u.confirmed_like_count,
                    s.session_id,s.generation,s.snapshot_revision,s.navigation_state,
                    (SELECT string_agg(a.action_id||a.status,',' ORDER BY a.action_id) FROM preference.swipe_action a WHERE a.user_id=u.user_id),
                    (SELECT string_agg(l.slot_no||l.slot_state||l.delivery_context,',' ORDER BY l.slot_no)
                       FROM preference.swipe_slot l WHERE l.session_id=s.session_id),
                    (SELECT count(*) FROM preference.recommendation_snapshot n WHERE n.user_id=u.user_id),
                    (SELECT count(*) FROM preference.command_receipt r WHERE r.user_id=u.user_id))
                  FROM preference.user_preference u JOIN preference.swipe_session s USING(user_id)
                 WHERE u.user_id=? AND s.status='ACTIVE'
                """, String.class, user) + guides();
    }

    private String guides() {
        return db.queryForList("""
                SELECT guide_code,claim_token,claimed_at,shown_at,terminal_action FROM preference.user_guide_history
                 WHERE user_id=? ORDER BY guide_code
                """, user).toString();
    }

    private String exposures() {
        return db.queryForList("""
                SELECT l.product_id,l.exposed_at FROM preference.swipe_slot l JOIN preference.swipe_session s USING(session_id)
                 WHERE s.user_id=? AND l.exposed_at IS NOT NULL ORDER BY l.slot_no
                """, user).toString();
    }

    private long position() {
        return db.queryForObject("""
                SELECT coalesce((navigation_state->>'personalPosition')::bigint,0) FROM preference.swipe_session
                 WHERE user_id=? AND status='ACTIVE'
                """, Long.class, user);
    }

    private String currentProduct() {
        return db.queryForObject("""
                SELECT l.product_id FROM preference.swipe_slot l JOIN preference.swipe_session s USING(session_id)
                 WHERE s.user_id=? AND s.status='ACTIVE' AND l.slot_no=(s.navigation_state->>'currentSlotNo')::int
                """, String.class, user);
    }

    private String action(String id) {
        return db.queryForObject("SELECT status FROM preference.swipe_action WHERE action_id=?", String.class, id);
    }

    // ---- 상품서비스 대역

    private Product put(Product p) {
        catalog.put(p.id(), p);
        return p;
    }

    private ObjectNode copy(Product p) {
        var node = json.createObjectNode().put("productId", p.id()).put("name", "상품" + p.id()).put("brand", "농장")
                .put("price", 2000).put("discountPrice", 900).put("soldOut", p.soldOut())
                .put("saleStatus", p.soldOut() ? "SOLD_OUT" : "ON_SALE").put("modeScope", "UNMAPPED").put("semanticId", "egg")
                .put("catalogVersion", "raw").put("sourceRevision", Long.toString(p.revision())).putNull("deletedAt")
                .put("reviewCount", 8).put("rating", 4.5);
        node.putArray("ingredients");
        node.putArray("imageUrls").add("copy.jpg");
        return node;
    }

    private ObjectNode item(Product p) {
        var node = json.createObjectNode().put("productId", p.id()).put("productVersion", Long.toString(p.revision()))
                .put("recommendable", !p.soldOut()).put("saleStatus", p.soldOut() ? "SOLD_OUT" : "ON_SALE")
                .put("categoryId", "food").put("homeCategoryId", "food").put("categoryName", "식품")
                .put("subcategoryId", "sub" + p.id()).put("departmentId", "34").putNull("productTypeId")
                .put("popularityScore", 100.0 - Integer.parseInt(p.id())).put("safetyMetadataVersion", "v1")
                .put("safetyInfoStatus", "COMPLETE").put("ingredientInfoStatus", "INCOMPLETE");
        node.putObject("price").put("amount", 900).put("currency", "KRW");
        node.putArray("attributeIds").add("11");
        node.putArray("ingredientIds");
        node.putArray("allergenIds").add(p.allergen());
        node.putArray("allergens").addObject().put("allergenCode", p.allergen()).put("relationType", "CONTAINS")
                .put("verificationStatus", "VERIFIED");
        return node;
    }

    private void release(String version) throws Exception {
        var items = catalog.values().stream().map(this::item).toList();
        String hash = CatalogVerifier.sha256(new JsonCanonicalizer(json.writeValueAsString(items)).getEncodedUTF8());
        var page = json.createObjectNode().put("status", "AVAILABLE").put("catalogVersion", version).putNull("nextCursor");
        page.putObject("manifest").put("dictionaryVersion", "d1").put("dictionaryContentSha256", digest)
                .put("mappingVersion", "home-category-v1.0").put("popularityVersion", "raw")
                .put("itemCount", items.size()).put("manifestHash", hash)
                .put("ingredientReleaseVersion", "ingredient-" + "1".repeat(64));
        page.set("items", json.valueToTree(items));
        when(api.snapshot(any(), anyMap())).thenAnswer(call -> ApiResponse.ok(
                version.equals(call.<Map<String, String>>getArgument(1).get("knownVersion"))
                        ? json.createObjectNode().put("status", "UNCHANGED").put("catalogVersion", version)
                                .put("manifestHash", hash) : page));
        sync.refresh();
        assertThat(index.current().state().version()).isEqualTo(version);
    }

    // EVT-006을 받은 뒤의 저장 처리만 실행한다. 수신과 중복 처리는 ProductChangedPostgresTest가 확인한다.
    private void event(String type, Product p) {
        var node = json.createObjectNode().put("productId", p.id()).put("changeType", type).put("sourceRevision", p.revision());
        if ("DELETED".equals(type)) node.putNull("name");
        else {
            node.put("name", "상품" + p.id()).put("brand", "농장").put("department", "34-달걀").put("categoryId", "food")
                    .put("categoryLeaf", "잎").put("imageUrl", "copy.jpg").put("productUrl", "https://shop/" + p.id())
                    .put("unit", "1팩").put("price", 2000).put("discountPrice", 900).put("soldOut", p.soldOut())
                    .put("recommendable", true).put("modeScope", "UNMAPPED").put("semanticId", "egg")
                    .put("reviewCount", 8).put("averageRating", 4.5);
            node.putArray("allergenLabels");
            node.putArray("attributeIds").add("11");
        }
        boolean deleted = "DELETED".equals(type);
        var event = new ProductChangedEvent("raw", OffsetDateTime.parse("2026-12-30T01:00:00Z"),
                deleted ? List.of() : List.of(node), deleted ? List.of(node) : List.of());
        tx.executeWithoutResult(status -> changes.apply(event));
    }
}
