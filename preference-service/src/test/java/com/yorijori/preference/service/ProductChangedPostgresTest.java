package com.yorijori.preference.service;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.yorijori.common.event.EventEnvelope;
import com.yorijori.common.event.EventInbox;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.preference.client.CatalogReader;
import com.yorijori.preference.client.CatalogSnapshotApi;
import com.yorijori.preference.dto.HomeCommand;
import com.yorijori.preference.dto.ProductChangedEvent;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.repository.ProductChangeRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.erdtman.jcs.JsonCanonicalizer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** EVT-006 수신과 추천판 적용의 정합성을 실제 PostgreSQL·Valkey로 확인한다. Catalog는 상품 판을 통일한 상태로 흉내 낸다. */
@SpringBootTest(properties = {
        "events.enabled=true", "events.retry-delay=100ms", "events.outbox.enabled=false", "events.product-changed.enabled=true",
        "preference.snapshot.enabled=true", "preference.snapshot.initial-delay-ms=3600000",
        "preference.snapshot.restore-initial-delay-ms=3600000",
        "preference.home.approved-dictionary=d1", "preference.home.approved-safety-metadata=v1", "INTERNAL_API_KEY=test-only",
        "spring.cloud.config.enabled=false", "eureka.client.enabled=false", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false"})
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class ProductChangedPostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");
    @Container @ServiceConnection(name = "redis")
    static final GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1").withExposedPorts(6379);

    private static final String STREAM = "catalog-events";
    private static final String DEAD = "catalog-events:preference-service:dead";

    /** 상품서비스의 현재 상품. 이벤트와 추천판, 일괄 조회가 모두 같은 판을 쓴다. */
    private record Product(String id, long revision, String name, long price, boolean soldOut, boolean recommendable,
                           String allergen) {
        Product next() { return new Product(id, revision + 1, name, price, soldOut, recommendable, allergen); }
        Product renamed(String value) { return new Product(id, revision, value, price, soldOut, recommendable, allergen); }
        Product priced(long value) { return new Product(id, revision, name, value, soldOut, recommendable, allergen); }
        Product soldOut(boolean value) { return new Product(id, revision, name, price, value, recommendable, allergen); }
        Product recommended(boolean value) { return new Product(id, revision, name, price, soldOut, value, allergen); }
        Product allergen(String value) { return new Product(id, revision, name, price, soldOut, recommendable, value); }
    }

    @Autowired JdbcTemplate db;
    @Autowired StringRedisTemplate redis;
    @Autowired JsonMapper json;
    @Autowired TransactionTemplate tx;
    @Autowired EventInbox inbox;
    @Autowired CatalogReader reader;
    @Autowired CatalogReplicaRepository replicas;
    @Autowired ProductChangeRepository changes;
    @Autowired ProductChangeService service;
    @Autowired IngredientRemapService ingredients;
    @Autowired CatalogIndex index;
    @Autowired CatalogIndexRestorer restorer;
    @Autowired HomeSupply supply;
    @Autowired HomeRepository home;
    @Autowired HomeService homeService;
    @Autowired RecommendationQueue queue;
    @Autowired @Qualifier("eventWorkers") SmartLifecycle workers;
    @MockitoBean CatalogSnapshotApi api;
    @TempDir Path temp;

    private final Map<String, Product> catalog = new TreeMap<>();
    private CatalogSync sync;
    private String digest;
    private long published;
    private Runnable duringDisplay = () -> {};

    @BeforeEach
    void prepare() throws Exception {
        db.execute("TRUNCATE preference.product_attribute_snapshot,preference.attribute_definition_snapshot,"
                + "preference.product_snapshot,preference.catalog_replica_state,preference.inbox_event CASCADE");
        redis.delete(DEAD);
        var dictionary = Files.writeString(temp.resolve("attrs.json"),
                "[{\"id\":11,\"scope\":\"food\",\"kind\":\"taste\",\"value\":\"sweet\",\"match_eligible\":true}]");
        digest = CatalogVerifier.sha256(Files.readAllBytes(dictionary));
        index.publish(null);
        sync = new CatalogSync(reader, new CatalogVerifier(json, "d1", "v1", dictionary.toString(), digest), replicas,
                index, ingredients, json);
        for (int i = 1; i <= 6; i++) {
            put(new Product("0" + i, 1, "상품" + i, 900 + i, false, true, "MILK"));
        }
        // I03은 언제나 상품서비스의 현재 값을 준다.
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
                        .put("name", p.name()).put("saleStatus", p.soldOut() ? "SOLD_OUT" : "ON_SALE")
                        .put("imageVersion", "img").put("imageUrl", "img.jpg")
                        .putObject("price").put("currency", "KRW").put("amount", p.price());
            }
            return ApiResponse.ok(page);
        });
    }

    @AfterEach
    void settle() {
        if (!workers.isRunning()) workers.start();
        await().atMost(Duration.ofSeconds(10)).until(queue::idle);
        // 다음 테스트의 TRUNCATE와 겹치지 않게 남은 이벤트를 모두 처리한다.
        await().atMost(Duration.ofSeconds(20)).until(this::drained);
    }

    // ---- 상품서비스 흉내

    private Product put(Product p) {
        catalog.put(p.id(), p);
        return p;
    }

    private ObjectNode copy(Product p) {
        var node = json.createObjectNode().put("productId", p.id()).put("name", p.name()).put("brand", "농장")
                .put("price", 2000).put("discountPrice", p.price()).put("soldOut", p.soldOut())
                .put("saleStatus", p.soldOut() ? "SOLD_OUT" : "ON_SALE").put("modeScope", "UNMAPPED").put("semanticId", "egg")
                .put("catalogVersion", "raw").put("sourceRevision", Long.toString(p.revision())).putNull("deletedAt")
                .put("reviewCount", 8).put("rating", 4.5);
        node.putArray("ingredients");
        node.putArray("imageUrls").add("copy.jpg");
        return node;
    }

    private ObjectNode item(Product p) {
        boolean candidate = p.recommendable() && !p.soldOut();
        var node = json.createObjectNode().put("productId", p.id()).put("productVersion", Long.toString(p.revision()))
                .put("recommendable", candidate).put("saleStatus", p.soldOut() ? "SOLD_OUT" : "ON_SALE")
                .put("categoryId", "food").put("homeCategoryId", "food").put("categoryName", "식품")
                .put("subcategoryId", "sub" + p.id()).put("departmentId", "34").putNull("productTypeId")
                .put("popularityScore", 100.0 - Integer.parseInt(p.id())).put("safetyMetadataVersion", "v1")
                .put("safetyInfoStatus", "COMPLETE").put("ingredientInfoStatus", "INCOMPLETE");
        node.putObject("price").put("amount", p.price()).put("currency", "KRW");
        node.putArray("attributeIds").add("11");
        node.putArray("ingredientIds");
        node.putArray("allergenIds").add(p.allergen());
        node.putArray("allergens").addObject().put("allergenCode", p.allergen()).put("relationType", "CONTAINS")
                .put("verificationStatus", "VERIFIED");
        return node;
    }

    /** 현재 상품으로 추천판을 발행한다. 동기화는 따로 부른다. */
    private String publish(String version) throws Exception {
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
        return hash;
    }

    private void release(String version) throws Exception {
        publish(version);
        sync.refresh();
        assertThat(index.current().state().version()).isEqualTo(version);
        assertThat(replicas.current().orElseThrow().version()).isEqualTo(version);
    }

    private ObjectNode change(String type, Product p) {
        var node = json.createObjectNode().put("productId", p.id()).put("changeType", type).put("sourceRevision", p.revision());
        if ("DELETED".equals(type)) return node.putNull("name");
        node.put("name", p.name()).put("brand", "농장").put("department", "34-달걀").put("categoryId", "food")
                .put("categoryLeaf", "잎" + p.revision()).put("imageUrl", "copy.jpg").put("productUrl", "https://shop/" + p.id())
                .put("unit", p.revision() + "팩").put("price", 2000).put("discountPrice", p.price())
                .put("soldOut", p.soldOut()).put("recommendable", p.recommendable()).put("modeScope", "UNMAPPED")
                .put("semanticId", "egg").put("reviewCount", 8).put("averageRating", 4.5);
        node.putArray("allergenLabels").addObject().put("allergenCode", p.allergen()).put("relationType", "CONTAINS")
                .put("verificationStatus", "VERIFIED");
        node.putArray("attributeIds").add("11");
        return node;
    }

    private ObjectNode delete(String id) {
        return change("DELETED", catalog.remove(id).next());
    }

    private Map<String, String> envelope(String eventId, ObjectNode... products) {
        var payload = json.createObjectNode().putNull("loadBatchId").put("catalogVersion", "raw")
                .put("changedAt", "2026-12-30T01:00:00Z");
        payload.putArray("products").addAll(List.of(products));
        return Map.of("eventId", eventId, "eventType", "ProductChanged", "aggregateType", "Catalog", "aggregateId", "raw",
                "aggregateRevision", Long.toString(++published), "schemaVersion", "1",
                "occurredAt", "2026-12-30T01:00:00Z", "payload", payload.toString());
    }

    private void send(Map<String, String> envelope) {
        redis.opsForStream().add(STREAM, envelope);
    }

    private boolean drained() {
        var groups = redis.opsForStream().groups(STREAM);
        var last = redis.opsForStream().info(STREAM).lastGeneratedId();
        return groups.stream().anyMatch(g -> g.groupName().equals("preference-service")
                && g.pendingCount() == 0 && g.lastDeliveredId().equals(last));
    }

    private void receive(ObjectNode... products) {
        send(envelope(UUID.randomUUID().toString(), products));
        await().atMost(Duration.ofSeconds(20)).until(this::drained);
    }

    // ---- 조회

    private Map<String, Object> row(String id) {
        var row = db.queryForMap("SELECT * FROM preference.product_snapshot WHERE product_id=?", id);
        row.remove("received_at");
        row.replaceAll((key, value) -> value == null ? null : value.toString());
        return row;
    }

    private long revision(String id) {
        return db.queryForObject("SELECT source_revision FROM preference.product_snapshot WHERE product_id=?", Long.class, id);
    }

    private List<Map<String, Object>> recommendationInput() {
        var rows = new ArrayList<>(db.queryForList("""
                SELECT product_id,source_payload->>'recommendationV2' item,source_payload->>'catalogCopy' copy
                  FROM preference.product_snapshot ORDER BY product_id
                """));
        rows.addAll(db.queryForList("SELECT * FROM preference.product_attribute_snapshot ORDER BY product_id"));
        rows.addAll(db.queryForList("SELECT * FROM preference.catalog_replica_state"));
        return rows;
    }

    private String user() {
        String user = UUID.randomUUID().toString();
        db.update("INSERT INTO preference.user_preference(user_id,confirmed_like_count,personalization_unlocked) VALUES (?,10,true)", user);
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                    allergy_selection_status,completed_at) VALUES (?,'v1','[]','[]','NONE',now())
                """, user);
        return user;
    }

    private Optional<HomeSupply.Batch> load(String user, String mode, int limit) {
        var state = home.state(user);
        return supply.load(new HomeSupply.Query(user, "s", state.epoch(), 0, state.revision(), state.constraints(),
                mode, null, null, null, null, limit, 0, List.of(), false));
    }

    private List<String> ids(HomeSupply.Batch batch) {
        return batch.cards().stream().map(c -> c.get("productId").asString()).toList();
    }

    // ---- 이벤트 반영

    @Test
    void createUpdateDeleteRestoreKeepRecommendationInput() throws Exception {
        release("rec-a");
        var before = recommendationInput();

        receive(change("UPDATED", put(catalog.get("01").next().renamed("새 이름").priced(700))));
        assertThat(row("01")).containsEntry("name", "새 이름").containsEntry("price_krw", "700.00")
                .containsEntry("list_price_krw", "2000.00").containsEntry("department", "34-달걀")
                .containsEntry("category_leaf", "잎2").containsEntry("unit", "2팩").containsEntry("source_revision", "2")
                .containsEntry("source_review_count", "8").containsEntry("deleted_at", null);
        assertThat(recommendationInput()).isEqualTo(before);

        receive(delete("01"));
        assertThat(row("01")).containsEntry("source_revision", "3").containsEntry("name", "새 이름");
        assertThat(row("01").get("deleted_at")).isNotNull();
        assertThat(recommendationInput()).isEqualTo(before);

        receive(change("CREATED", put(new Product("01", 4, "복구", 800, false, true, "EGG"))));
        assertThat(row("01")).containsEntry("source_revision", "4").containsEntry("name", "복구").containsEntry("deleted_at", null);
        assertThat(recommendationInput()).isEqualTo(before);

        receive(change("CREATED", new Product("99", 1, "신규", 500, false, true, "EGG")));
        assertThat(row("99")).containsEntry("name", "신규").containsEntry("source_revision", "1");
        assertThat(replicas.current().orElseThrow().version()).isEqualTo("rec-a");
        assertThat(redis.hasKey(DEAD)).isFalse();
    }

    @Test
    void duplicatesAndOldRevisionsAreIgnoredPerProduct() throws Exception {
        release("rec-a");
        var old1 = change("UPDATED", catalog.get("01").next().renamed("옛것"));
        var old2 = change("UPDATED", catalog.get("02").next().renamed("먼저 온 02"));
        var latest = envelope(UUID.randomUUID().toString(), change("UPDATED", put(catalog.get("01").next().next().renamed("최신"))));
        send(latest);
        send(latest);
        // 같은 이벤트 안에서도 상품마다 판단한다.
        receive(old1, old2);

        assertThat(row("01")).containsEntry("name", "최신").containsEntry("source_revision", "3");
        assertThat(row("02")).containsEntry("name", "먼저 온 02").containsEntry("source_revision", "2");
        assertThat(db.queryForObject("SELECT count(*) FROM preference.inbox_event WHERE consumer_name='preference-service.EVT-006'",
                Integer.class)).isEqualTo(2);
        // 저장한 판과 같은 판을 다른 내용으로 다시 보내도 바뀌지 않는다.
        var stored = row("01");
        receive(change("UPDATED", catalog.get("01").renamed("같은 판 다른 값").soldOut(true)));
        assertThat(row("01")).isEqualTo(stored);
    }

    @Test
    void tombstoneOfUnknownProductBlocksLateCreate() {
        receive(change("DELETED", new Product("77", 5, null, 0, false, false, "EGG")));
        receive(change("CREATED", new Product("77", 4, "늦은 생성", 500, false, true, "EGG")));
        assertThat(row("77")).containsEntry("source_revision", "5");
        assertThat(row("77").get("deleted_at")).isNotNull();
        receive(change("CREATED", new Product("77", 6, "복구", 500, false, true, "EGG")));
        assertThat(row("77")).containsEntry("name", "복구").containsEntry("deleted_at", null);
    }

    @Test
    void invalidEventIsQuarantinedAndLaterEventsContinue() throws Exception {
        release("rec-a");
        receive(change("UPDATED", catalog.get("01").next()).put("price", -1), change("UPDATED", catalog.get("02").next()));
        assertThat(redis.opsForStream().size(DEAD)).isEqualTo(1);
        assertThat(revision("02")).isEqualTo(1);
        receive(change("UPDATED", catalog.get("02").next()));
        assertThat(revision("02")).isEqualTo(2);
    }

    // ---- 도착 순서

    @ParameterizedTest
    @CsvSource({"false,true,EGG", "true,true,MILK", "false,false,MILK"})
    void arrivalOrderDoesNotChangeTheFinalCopy(boolean soldOut, boolean recommendable, String allergen) throws Exception {
        release("rec-a");
        // 이전 판의 이벤트로 채운 보조 열이 다음 판에 남지 않는지도 함께 본다.
        put(catalog.get("01").next());
        put(catalog.get("02").next());
        receive(change("UPDATED", catalog.get("01")), change("UPDATED", catalog.get("02")));
        for (String id : List.of("01", "02")) {
            put(catalog.get(id).next().renamed("같은 상품").priced(500).soldOut(soldOut).recommended(recommendable).allergen(allergen));
        }
        receive(change("UPDATED", catalog.get("01")));
        release("rec-b");
        receive(change("UPDATED", catalog.get("02")));

        var eventFirst = comparable("01");
        assertThat(comparable("02")).isEqualTo(eventFirst);
        assertThat(eventFirst).containsEntry("category_leaf", "잎3").containsEntry("unit", "3팩").containsEntry("source_revision", "3");
        boolean candidate = recommendable && !soldOut;
        assertThat(home.products(List.of("01", "02"), "rec-b")).hasSize(candidate ? 2 : 0);
        assertThat(db.queryForObject("SELECT count(*) FROM preference.product_attribute_snapshot WHERE product_id IN ('01','02')",
                Integer.class)).isEqualTo(2);
        assertThat(ids(load(user(), "POPULAR", 6).orElseThrow())).hasSize(candidate ? 6 : 4);
    }

    // 상품마다 다른 ID와 인기 점수, 주소만 맞춰 비교한다.
    private Map<String, Object> comparable(String id) {
        var row = row(id);
        row.replaceAll((key, value) -> value == null ? null : value.toString()
                .replace("\"" + id + "\"", "ID").replace("sub" + id, "SUB").replace("shop/" + id, "URL")
                .replaceAll("\"popularityScore\": [0-9.]+", "SCORE"));
        row.remove("product_id");
        return row;
    }

    @Test
    void deleteAndReleaseConvergeInEitherOrder() throws Exception {
        release("rec-a");
        var first = delete("01");
        var second = delete("02");
        receive(first);
        release("rec-b");
        receive(second);
        for (String id : List.of("01", "02")) {
            assertThat(row(id)).containsEntry("source_revision", "2");
            assertThat(row(id).get("deleted_at")).isNotNull();
            assertThat(row(id).get("source_payload").toString()).doesNotContain("recommendationV2");
        }
        assertThat(ids(load(user(), "POPULAR", 6).orElseThrow())).containsExactly("03", "04", "05", "06");
        // 복구를 담은 추천판이 이벤트보다 먼저 와도 되살아나고, 늦은 삭제 이벤트는 무시한다.
        put(new Product("01", 3, "복구", 900, false, true, "MILK"));
        release("rec-c");
        receive(first);
        assertThat(ids(load(user(), "POPULAR", 6).orElseThrow())).containsExactly("01", "03", "04", "05", "06");
    }

    // ---- 추천 차단과 보충

    @ParameterizedTest
    @CsvSource({"DELETED,POPULAR", "DELETED,PERSONAL", "SOLD_OUT,POPULAR", "SOLD_OUT,PERSONAL", "NOT_RECOMMENDABLE,POPULAR",
            "NOT_RECOMMENDABLE,PERSONAL", "SAFETY,POPULAR", "SAFETY,PERSONAL"})
    void changedProductIsReplacedUntilNextReleaseConfirmsIt(String kind, String mode) throws Exception {
        release("rec-a");
        String user = user();
        assertThat(ids(load(user, mode, 2).orElseThrow())).containsExactly("01", "02");
        var now = catalog.get("01").next();
        receive(switch (kind) {
            case "DELETED" -> delete("01");
            case "SOLD_OUT" -> change("UPDATED", put(now.soldOut(true)));
            case "NOT_RECOMMENDABLE" -> change("UPDATED", put(now.recommended(false)));
            default -> change("UPDATED", put(now.allergen("EGG")));
        });
        var batch = load(user, mode, 2).orElseThrow();
        assertThat(ids(batch)).containsExactly("02", "03");
        assertThat(batch.exhausted()).isFalse();
        assertThat(ids(load(user, mode, 6).orElseThrow())).containsExactlyInAnyOrder("02", "03", "04", "05", "06");
        assertThat(home.blocked(index.current().personal())).containsExactly(entry("01", "SAFETY".equals(kind)));

        release("rec-b");
        assertThat(ids(load(user, mode, 6).orElseThrow()).contains("01")).isEqualTo("SAFETY".equals(kind));
        if ("SAFETY".equals(kind)) return;
        // 다시 팔 수 있게 된 상품도 다음 추천판이 확인한 뒤에만 돌아온다.
        var restored = put(new Product("01", 3, "복구", 900, false, true, "MILK"));
        receive(change("DELETED".equals(kind) ? "CREATED" : "UPDATED", restored));
        assertThat(ids(load(user, mode, 6).orElseThrow())).doesNotContain("01");
        release("rec-c");
        assertThat(ids(load(user, mode, 6).orElseThrow())).contains("01");
    }

    @ParameterizedTest
    @ValueSource(strings = {"POPULAR", "PERSONAL"})
    void waitingForConfirmationIsNotExhaustion(String mode) throws Exception {
        release("rec-a");
        String user = user();
        var changed = new ArrayList<ObjectNode>();
        for (String id : List.of("01", "02", "03", "04", "05")) changed.add(delete(id));
        var waiting = put(catalog.get("06").next().priced(100));
        receive(changed.toArray(ObjectNode[]::new));
        receive(change("UPDATED", waiting));
        assertThat(load(user, mode, 2)).isEmpty();
        receive(change("UPDATED", put(catalog.get("06").next().soldOut(true))));
        assertThat(load(user, mode, 2).orElseThrow().exhausted()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"POPULAR", "PERSONAL"})
    void deliveredQueueSkipsChangedCardsAndRefills(String mode) throws Exception {
        release("rec-a");
        String user = user();
        var opened = homeService.command(user, "SCOPE", new HomeCommand.Scope(UUID.randomUUID().toString(),
                null, null, null, null, mode, null, "CARD", null, null, null, null));
        String session = opened.get("sessionId").asString();
        String generation = opened.get("scopeGeneration").asString();
        homeService.cards(user, new HomeCommand.Cards(session, generation, opened.get("nextCursor").asString(), 2));
        receive(delete("03"));

        var cards = homeService.cards(user, new HomeCommand.Cards(session, generation, null, 10));
        assertThat(shown(cards)).containsExactly("01", "02");
        cards = homeService.cards(user, new HomeCommand.Cards(session, generation, cards.get("nextCursor").asString(), 10));
        assertThat(shown(cards)).containsExactlyInAnyOrder("04", "05", "06");
        assertThat(cards.get("exhausted").asBoolean()).isFalse();
    }

    private List<String> shown(tools.jackson.databind.JsonNode response) {
        var ids = new ArrayList<String>();
        response.get("cards").forEach(card -> ids.add(card.get("productId").asString()));
        return ids;
    }

    @Test
    void changeArrivingWhileDisplayLoadsIsNotServed() throws Exception {
        release("rec-a");
        String user = user();
        var once = new AtomicBoolean();
        var removed = change("DELETED", catalog.get("01").next());
        duringDisplay = () -> {
            if (once.compareAndSet(false, true)) receive(removed);
        };
        var scope = new HomeCommand.Scope(UUID.randomUUID().toString(), null, null, null, null, "POPULAR", null, "CARD",
                null, null, null, null);
        assertThatThrownBy(() -> homeService.command(user, "SCOPE", scope))
                .isInstanceOf(com.yorijori.common.exception.BusinessException.class);
        assertThat(shown(homeService.command(user, "SCOPE", scope))).containsExactly("02", "03");
    }

    // ---- 추천판 적용과의 경합

    @Test
    void eventWaitsForReleaseAndNeitherLosesItsUpdate() throws Exception {
        release("rec-a");
        var state = replicas.current();
        put(catalog.get("01").next().renamed("판 2"));
        publish("rec-b");
        var newer = change("UPDATED", catalog.get("01").next().renamed("판 3").soldOut(true));
        var inside = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var page = reader.first(null, null);
        var verifier = (CatalogVerifier) ReflectionTestUtils.getField(sync, "verifier");
        var release = verifier.verify("rec-b", page.get("manifest"), reader.items(page));
        var copies = catalog.values().stream().map(p -> (tools.jackson.databind.JsonNode) copy(p)).toList();
        var applying = CompletableFuture.runAsync(() -> replicas.apply(state, release, copies, () -> {
            inside.countDown();
            try {
                assertThat(resume.await(20, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            return 0;
        }));
        try {
            assertThat(inside.await(20, TimeUnit.SECONDS)).isTrue();
            send(envelope(UUID.randomUUID().toString(), newer));
            await().atMost(Duration.ofSeconds(10)).until(() -> db.queryForObject("""
                    SELECT count(*) FROM pg_locks WHERE NOT granted
                       AND relation='preference.catalog_replica_state'::regclass
                    """, Integer.class) == 1);
            assertThat(revision("01")).isEqualTo(1);
        } finally {
            resume.countDown();
        }
        applying.get(20, TimeUnit.SECONDS);
        await().atMost(Duration.ofSeconds(20)).until(this::drained);
        assertThat(row("01")).containsEntry("name", "판 3").containsEntry("source_revision", "3");
        assertThat(replicas.current().orElseThrow().version()).isEqualTo("rec-b");
        assertThat(home.products(List.of("01", "02"), "rec-b")).extracting(HomeRepository.Product::id).containsExactly("02");
        assertThat(home.blocked(index.current().personal())).containsExactly(entry("01", false));
    }

    @Test
    void concurrentBatchesInDifferentOrderFinishWithLatestRevisions() throws Exception {
        release("rec-a");
        var pool = Executors.newFixedThreadPool(6);
        try {
            var work = new ArrayList<Future<?>>();
            for (int n = 2; n <= 31; n++) {
                long revision = n;
                var products = new ArrayList<ObjectNode>();
                catalog.values().forEach(p -> products.add(change("UPDATED",
                        new Product(p.id(), revision, "판" + revision, 900, false, true, "MILK"))));
                if (n % 2 == 0) Collections.reverse(products);
                var event = EventEnvelope.from(envelope(UUID.randomUUID().toString(), products.toArray(ObjectNode[]::new)));
                work.add(pool.submit(() -> tx.executeWithoutResult(s -> changes.apply(ProductChangedEvent.from(event)))));
            }
            // 오래된 추천판을 다시 적용하려는 시도도 섞는다.
            var state = replicas.current();
            index.publish(null);
            work.add(pool.submit(() -> sync.refresh()));
            for (var each : work) each.get(60, TimeUnit.SECONDS);
            assertThat(replicas.current()).isEqualTo(state);
        } finally {
            pool.shutdownNow();
        }
        assertThat(db.queryForList("SELECT DISTINCT source_revision||name FROM preference.product_snapshot", String.class))
                .containsExactly("31판31");
    }

    @Test
    void olderReleaseCannotRevertNewerEventAndNormalProductsContinue() throws Exception {
        release("rec-a");
        put(catalog.get("02").next());
        publish("rec-b"); // 이 판을 만든 뒤 01이 바뀌었다
        receive(change("UPDATED", put(catalog.get("01").next().renamed("최신"))));
        sync.refresh();
        assertThat(index.current().state().version()).isEqualTo("rec-a");
        assertThat(row("01")).containsEntry("name", "최신");
        // 02는 I06의 판이 앞서므로 그 이벤트까지 받은 뒤 정상 상품으로 이어간다.
        receive(change("UPDATED", catalog.get("02")));
        assertThat(ids(load(user(), "POPULAR", 6).orElseThrow())).containsExactly("03", "04", "05", "06");
        release("rec-c");
        assertThat(ids(load(user(), "POPULAR", 6).orElseThrow())).hasSize(6);
    }

    // ---- 중단과 재시작

    @Test
    void stoppedConsumerCatchesUpAndMissingEventIsRecoveredByRepublishing() throws Exception {
        release("rec-a");
        workers.stop();
        var lost = envelope(UUID.randomUUID().toString(), change("UPDATED", put(catalog.get("01").next().renamed("누락"))));
        var id = redis.opsForStream().add(STREAM, lost);
        redis.opsForStream().delete(STREAM, id);
        send(envelope(UUID.randomUUID().toString(), change("UPDATED", put(catalog.get("02").next().renamed("밀린 변경")))));
        assertThat(revision("02")).isEqualTo(1);
        workers.start();
        await().atMost(Duration.ofSeconds(20)).until(this::drained);
        assertThat(row("02")).containsEntry("name", "밀린 변경");
        assertThat(revision("01")).isEqualTo(1);

        send(lost); // 같은 eventId로 다시 보낸다
        await().atMost(Duration.ofSeconds(20)).until(this::drained);
        assertThat(row("01")).containsEntry("name", "누락").containsEntry("source_revision", "2");
    }

    @Test
    void failedTransactionLeavesNoInboxRecordSoTheEventCanBeRetried() throws Exception {
        release("rec-a");
        var event = EventEnvelope.from(envelope(UUID.randomUUID().toString(), change("UPDATED", catalog.get("01").next())));
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            assertThat(inbox.markProcessed(ProductChangeService.CONSUMER_NAME, "catalog-service", event)).isTrue();
            service.apply(event);
            throw new IllegalStateException("crash");
        })).hasMessage("crash");
        assertThat(revision("01")).isEqualTo(1);
        assertThat(db.queryForObject("SELECT count(*) FROM preference.inbox_event", Integer.class)).isZero();
        // 트랜잭션 밖에서는 상품만 따로 저장되지 않는다.
        assertThatThrownBy(() -> service.apply(event))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
    }

    @Test
    void restartRestoresAppliedReleaseEvenWhenAProductIsNewer() throws Exception {
        release("rec-a");
        var before = index.current();
        receive(change("UPDATED", put(catalog.get("01").next().allergen("EGG"))));
        index.publish(null); // 재시작하면 메모리 색인이 없다
        sync.refresh(); // 같은 추천판을 다시 받아도 01의 판이 달라 적용할 수 없다
        assertThat(index.current()).isNull();
        assertThat(load(user(), "POPULAR", 2)).isEmpty();

        restorer.restore();
        assertThat(index.current().state()).isEqualTo(before.state());
        assertThat(index.current().personal().keySet()).isEqualTo(before.personal().keySet());
        assertThat(ids(load(user(), "POPULAR", 2).orElseThrow())).containsExactly("02", "03");
        assertThat(ids(load(user(), "PERSONAL", 2).orElseThrow())).containsExactly("02", "03");
        sync.refresh();
        assertThat(index.current().state().version()).isEqualTo("rec-a");
        release("rec-b");
        assertThat(ids(load(user(), "POPULAR", 2).orElseThrow())).containsExactly("01", "02");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CONTENT", "DICTIONARY", "SAFETY", "REVOKED"})
    void restoreRequiresTheOriginalApprovedContent(String broken) throws Exception {
        release("rec-a");
        index.publish(null);
        Object target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(restorer);
        try {
            switch (broken) {
                case "CONTENT" -> db.update("""
                        UPDATE preference.product_snapshot SET source_payload=
                            jsonb_set(source_payload,'{recommendationV2,allergenIds}','[]') WHERE product_id='03'
                        """);
                case "DICTIONARY" -> ReflectionTestUtils.setField(target, "dictionary", "d2");
                case "SAFETY" -> ReflectionTestUtils.setField(target, "safety", "v2");
                default -> replicas.revoke("rec-a");
            }
            restorer.restore();
            assertThat(index.current()).isNull();
        } finally {
            ReflectionTestUtils.setField(target, "dictionary", "d1");
            ReflectionTestUtils.setField(target, "safety", "v1");
        }
    }
}
