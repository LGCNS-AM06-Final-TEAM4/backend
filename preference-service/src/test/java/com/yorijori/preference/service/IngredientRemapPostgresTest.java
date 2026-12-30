package com.yorijori.preference.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.preference.client.CatalogReader;
import com.yorijori.preference.client.CatalogSnapshotApi;
import com.yorijori.preference.domain.CatalogRelease;
import com.yorijori.preference.dto.HomeCommand;
import com.yorijori.preference.dto.OnboardingRequest;
import com.yorijori.preference.dto.ProfilePatch;
import com.yorijori.preference.dto.ResetRequest;
import com.yorijori.preference.dto.SwipeCommand;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.repository.ProfileRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** 승인 대응표 파일부터 추천판 적용, 홈, PREF-I01까지 잇는다. 재료와 승인은 모두 합성 값이다. */
@SpringBootTest(properties = {"spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.data.redis.password=test-only", "management.health.redis.enabled=false", "INTERNAL_API_KEY=test-only",
        "preference.snapshot.enabled=true", "preference.snapshot.initial-delay-ms=3600000",
        "preference.onboarding.ingredient-release-version=ingredient-1111111111111111111111111111111111111111111111111111111111111111",
        "preference.onboarding.ingredients[0].semantic-id=KEEP", "preference.onboarding.ingredients[0].name=유지",
        "preference.onboarding.ingredients[1].semantic-id=NEW", "preference.onboarding.ingredients[1].name=새이름",
        "preference.onboarding.ingredients[2].semantic-id=S1", "preference.onboarding.ingredients[2].name=나뉜재료",
        "preference.home.approved-dictionary=d1", "preference.home.approved-safety-metadata=v1"})
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class IngredientRemapPostgresTest {
    private static final String D1 = "ingredient-" + "1".repeat(64);
    private static final String D2 = "ingredient-" + "2".repeat(64);
    private static final String D3 = "ingredient-" + "3".repeat(64);
    private static final String D4 = "ingredient-" + "4".repeat(64);
    private static final List<String> IDS1 = List.of("KEEP", "OLD", "MA", "MB", "SP", "CH", "RM", "ONE", "MISS");
    private static final List<String> IDS2 = List.of("KEEP", "NEW", "M", "S1", "S2", "CH", "ONE", "MISS");

    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @Autowired CatalogReplicaRepository replicas;
    @Autowired CatalogReader reader;
    @Autowired CatalogIndex index;
    @Autowired IngredientRemapService remap;
    @Autowired IngredientSettlement settlement;
    @Autowired IngredientMappings mappings;
    @Autowired OnboardingCatalog options;
    @Autowired ProfileRepository profiles;
    @Autowired ProfileService profile;
    @Autowired OnboardingService onboarding;
    @Autowired HomeService homeService;
    @Autowired HomeRepository home;
    @Autowired SwipeService swipe;
    @Autowired ResetService resets;
    @Autowired CombinationContextService context;
    @Autowired RecommendationQueue queue;
    @Autowired TransactionTemplate transactions;
    @MockitoBean CatalogSnapshotApi api;
    @TempDir Path temp;
    private CatalogSync sync;
    private String digest;

    @BeforeEach
    void prepare() throws Exception {
        db.execute("TRUNCATE preference.user_preference,preference.product_snapshot,preference.catalog_replica_state,"
                + "preference.attribute_definition_snapshot,preference.outbox_event,preference.privacy_operation CASCADE");
        index.publish(null);
        ReflectionTestUtils.setField(options, "ingredientRelease", D1);
        use(null, null);
        Path file = Files.writeString(temp.resolve("attrs.json"),
                "[{\"id\":11,\"scope\":\"food\",\"kind\":\"taste\",\"value\":\"sweet\",\"match_eligible\":true}]");
        digest = CatalogVerifier.sha256(Files.readAllBytes(file));
        sync = new CatalogSync(reader, new CatalogVerifier(json, "d1", "v1", file.toString(), digest), replicas, index, remap, json);
    }

    @AfterEach
    void awaitRefreshes() {
        org.awaitility.Awaitility.await().atMost(10, TimeUnit.SECONDS).until(queue::idle);
    }

    // ---- 추천판과 대응표 ----

    /** 상품 1~6. 1번에만 재료를 넣는다. */
    private String publish(String version, String release, String... ingredients) throws Exception {
        var items = json.createArrayNode();
        var copies = json.createArrayNode();
        for (int i = 1; i <= 6; i++) {
            String id = Integer.toString(i);
            var item = (ObjectNode) json.readTree("""
                    {"productVersion":"3","recommendable":true,"saleStatus":"ON_SALE","categoryId":"meat_egg",
                     "homeCategoryId":"meat_egg","categoryName":"고기·달걀","departmentId":"34","productTypeId":null,
                     "price":{"amount":900,"currency":"KRW"},"attributeIds":["11"],"popularityScore":100.0,
                     "safetyMetadataVersion":"v1","safetyInfoStatus":"COMPLETE","ingredientInfoStatus":"COMPLETE",
                     "ingredientIds":[],"allergenIds":["MILK"],
                     "allergens":[{"allergenCode":"MILK","relationType":"CONTAINS","verificationStatus":"VERIFIED"}]}
                    """);
            item.put("productId", id).put("subcategoryId", "sub" + id);
            var copy = (ObjectNode) json.readTree("""
                    {"name":"고기","price":1000,"discountPrice":900,"soldOut":false,"saleStatus":"ON_SALE",
                     "catalogVersion":"raw","sourceRevision":"3","deletedAt":null,"reviewCount":8,"rating":4}
                    """);
            copy.put("productId", id);
            var named = copy.putArray("ingredients");
            if (i == 1) {
                item.set("ingredientIds", json.valueToTree(ingredients));
                for (String ingredient : ingredients) named.addObject().put("semanticId", ingredient).put("name", ingredient);
            }
            items.add(item);
            copies.add(copy);
        }
        String hash = CatalogVerifier.sha256(new org.erdtman.jcs.JsonCanonicalizer(json.writeValueAsString(items)).getEncodedUTF8());
        var page = json.createObjectNode().put("status", "AVAILABLE").put("catalogVersion", version).putNull("nextCursor");
        page.putObject("manifest").put("dictionaryVersion", "d1").put("dictionaryContentSha256", digest)
                .put("mappingVersion", "home-category-v1.0").put("popularityVersion", "raw").put("itemCount", 6)
                .put("manifestHash", hash);
        if (release != null) ((ObjectNode) page.get("manifest")).put("ingredientReleaseVersion", release);
        page.set("items", items);
        doAnswer(call -> {
            Map<String, String> query = call.getArgument(1);
            return ApiResponse.ok(version.equals(query.get("knownVersion")) && hash.equals(query.get("knownManifestHash"))
                    ? json.createObjectNode().put("status", "UNCHANGED").put("catalogVersion", version).put("manifestHash", hash)
                    : page);
        }).when(api).snapshot(anyString(), anyMap());
        var all = json.createObjectNode().put("hasNext", false);
        all.set("items", copies);
        doReturn(ApiResponse.ok(all)).when(api).copies(anyString(), anyMap());
        doAnswer(call -> {
            var response = json.createObjectNode();
            response.putArray("missingProductIds");
            var rows = response.putArray("items");
            for (String id : call.<CatalogSnapshotApi.DisplayRequest>getArgument(1).productIds()) {
                rows.addObject().put("productId", id).put("productVersion", "3").put("name", "고기")
                        .put("saleStatus", "ON_SALE").put("imageVersion", "img").put("imageUrl", "img.jpg")
                        .putObject("price").put("currency", "KRW").put("amount", 900);
            }
            return ApiResponse.ok(response);
        }).when(api).display(anyString(), any());
        return hash;
    }

    private void apply(String version, String release, String... ingredients) throws Exception {
        publish(version, release, ingredients);
        sync.refresh();
        assertThat(replicas.current().orElseThrow().version()).isEqualTo(version);
        assertThat(replicas.current().orElseThrow().ingredientRelease()).isEqualTo(release);
    }

    private ObjectNode mapping(String from, List<String> fromIds, String to, List<String> toIds) {
        var root = json.createObjectNode().put("schemaVersion", "ingredient-mapping-1")
                .put("mappingVersion", "synthetic-1").put("status", "APPROVED");
        root.set("source", json.valueToTree(Map.of("releaseVersion", from, "activeIds", fromIds)));
        root.set("target", json.valueToTree(Map.of("releaseVersion", to, "activeIds", toIds)));
        root.putArray("entries");
        return root;
    }

    private ObjectNode entry(ObjectNode root, String relation, String source, String... targets) {
        var entry = ((ArrayNode) root.get("entries")).addObject().put("sourceId", source)
                .put("relation", relation).put("evidence", "합성 근거");
        entry.set("targetIds", json.valueToTree(targets));
        var reviews = entry.putArray("reviews");
        for (String reviewer : List.of("검수자A", "검수자B")) {
            reviews.addObject().put("reviewer", reviewer).put("decision", "APPROVED").put("reviewedAt", "2026-12-29T00:00:00Z");
        }
        return entry;
    }

    /** MISS는 행이 없고 ONE은 한 명만 승인했다. */
    private ObjectNode standard() {
        var root = mapping(D1, IDS1, D2, IDS2);
        entry(root, "SAME_MEANING", "KEEP", "KEEP");
        entry(root, "SAME_MEANING", "OLD", "NEW");
        entry(root, "MERGE", "MA", "M");
        entry(root, "MERGE", "MB", "M");
        entry(root, "SPLIT", "SP", "S1", "S2");
        entry(root, "MEANING_CHANGED", "CH", "CH");
        entry(root, "REMOVED", "RM");
        ((ArrayNode) entry(root, "SAME_MEANING", "ONE", "ONE").get("reviews")).remove(1);
        return root;
    }

    /** 승인 파일을 바꿔 다시 시작한 상태. 운영 생성자로 읽은 결과를 떠 있는 빈에 옮긴다. */
    private void use(ObjectNode forward, ObjectNode reverse) throws Exception {
        var file = save("forward.json", forward);
        var back = save("reverse.json", reverse);
        install(new IngredientMappings(file[0], file[1], back[0], back[1]));
    }

    private void install(IngredientMappings loaded) {
        for (String field : List.of("forward", "reverse", "broken", "verified")) {
            ReflectionTestUtils.setField(mappings, field, ReflectionTestUtils.getField(loaded, field));
        }
        index.publish(null);
    }

    private String[] save(String name, ObjectNode root) throws Exception {
        if (root == null) return new String[] {"", ""};
        byte[] bytes = json.writeValueAsBytes(root);
        return new String[] {Files.write(temp.resolve(name), bytes).toString(), CatalogVerifier.sha256(bytes)};
    }

    // ---- 사용자 ----

    private String user() {
        String user = UUID.randomUUID().toString();
        db.update("INSERT INTO preference.user_preference(user_id,authority_revision) VALUES (?,5)", user);
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                    allergy_selection_status,completed_at,revision,household_size_band,cooking_frequency)
                VALUES (?,'v1','["SOLO"]','[]','NONE',now(),1,'ONE','DAILY')
                """, user);
        return user;
    }

    private String register(String user, String state, String release, String ingredient) {
        return transactions.execute(tx -> {
            db.queryForList("SELECT user_id FROM preference.user_preference WHERE user_id=? FOR UPDATE", user);
            replicas.holdCurrent();
            String key = insert(user, state, release, ingredient);
            settlement.settle(user, epoch(user));
            return key;
        });
    }

    private String insert(String user, String state, String release, String ingredient) {
        String key = UUID.randomUUID().toString();
        boolean direct = "DIRECT".equals(state);
        if (!direct) {
            boolean confirmed = "CONFIRMED".equals(state);
            db.update("""
                    INSERT INTO preference.swipe_session(session_id,user_id,generation,scope_key,mode,status)
                    VALUES (?,?,0,'ALL','POPULAR','CLOSED')
                    """, key, user);
            db.update("""
                    INSERT INTO preference.swipe_action(action_id,user_id,session_id,command_id,product_id,preference_epoch,
                        event_ord,action_type,status,occurred_at,activity_date,committed_at,frozen_attribute_ids,
                        dictionary_version,catalog_version,scoring_policy_version,applied_weight,payload)
                    SELECT ?,user_id,?,?,'1',preference_epoch,CASE WHEN ? THEN next_event_ord END,'CANNOT_EAT',?,now(),
                           current_date,CASE WHEN ? THEN now() END,'[]','d1','rec-a','5.11',0,'{}'
                      FROM preference.user_preference WHERE user_id=?
                    """, key, key, key, confirmed, state, confirmed, user);
            if (confirmed) db.update("UPDATE preference.user_preference SET next_event_ord=next_event_ord+1 WHERE user_id=?", user);
        }
        db.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,display_name,
                    status,preference_epoch,source_action_id,mapping_dictionary_version)
                VALUES (?,?,?,'INGREDIENT',?,?,'ACTIVE',?,?,?)
                """, key, user, direct ? "DIRECT" : "SWIPE", ingredient, ingredient, direct ? null : epoch(user),
                direct ? null : key, release);
        return key;
    }

    private long epoch(String user) {
        return db.queryForObject("SELECT preference_epoch FROM preference.user_preference WHERE user_id=?", Long.class, user);
    }

    private ProfileService.Safety safety(String user) {
        var found = profiles.find(user).orElseThrow();
        return profile.safety(found, profiles.constraints(user, found.epoch()));
    }

    private long version(String user) {
        return profiles.find(user).orElseThrow().constraintVersion();
    }

    private long revision(String user) {
        return profiles.find(user).orElseThrow().version();
    }

    private String reason(String user) {
        return profile.unresolved(user).stream().map(ProfileService.Unresolved::reason).reduce((a, b) -> a + "," + b).orElse(null);
    }

    private int events(String user) {
        return db.queryForObject("SELECT count(*) FROM preference.outbox_event WHERE aggregate_id=?", Integer.class, user);
    }

    /** 등록 원본과 행동 원장. 전환은 이 값을 바꾸면 안 된다. */
    private List<Map<String, Object>> originals() {
        var rows = new ArrayList<>(db.queryForList("SELECT * FROM preference.user_constraint ORDER BY constraint_id"));
        rows.addAll(db.queryForList("SELECT action_id,status,event_ord,dictionary_version,catalog_version,payload::text"
                + " FROM preference.swipe_action ORDER BY action_id"));
        return rows;
    }

    private HomeCommand.Scope scope() {
        return new HomeCommand.Scope(UUID.randomUUID().toString(), null, null, null, null, "POPULAR", null, "CARD",
                null, null, null, null);
    }

    private JsonNode open(String user) {
        return homeService.command(user, "SCOPE", scope());
    }

    private void assertBlocked(String user) {
        assertThat(safety(user).ingredientReady()).isFalse();
        assertUnavailable(() -> open(user));
        assertUnavailable(() -> homeService.summary(user));
        assertThatThrownBy(() -> context.read(user)).isInstanceOfSatisfying(CombinationContextService.NotReady.class,
                e -> assertThat(e.reason()).isEqualTo(CombinationContextService.Failure.INGREDIENT_DICTIONARY_MISMATCH));
        // 일반 검색은 알레르기만 본다.
        assertThat(profile.search(user).allergenCodes()).isEmpty();
    }

    private void assertServed(String user, String... effective) {
        assertThat(safety(user).ready()).isTrue();
        assertThat(safety(user).ingredients()).containsExactly(effective);
        assertThat(open(user).get("cards")).isNotEmpty();
        assertThat(context.read(user)).isPresent();
    }

    private static void assertUnavailable(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode().status()).isEqualTo(503));
    }

    // ---- 전환 ----

    @Test
    void convertsEveryStateAndKeepsOriginals() throws Exception {
        apply("rec-a", D1, "OLD");
        String user = user(), merged = user(), staged = user(), plain = user();
        register(user, "DIRECT", D1, "KEEP");
        register(user, "CONFIRMED", D1, "OLD");
        register(staged, "STAGED_SAFETY", D1, "MA");
        register(merged, "DIRECT", D1, "MA");
        register(merged, "PENDING", D1, "MB");
        var before = originals();
        long plainVersion = version(plain), userVersion = version(user);
        use(standard(), null);
        var survey = remap.survey(D2);
        assertThat(survey.users()).isEqualTo(3);
        assertThat(survey.resolved()).isEqualTo(Map.of("DIRECT", 2, "CONFIRMED", 1, "STAGED_SAFETY", 1, "PENDING", 1));
        assertThat(replicas.current().orElseThrow().version()).isEqualTo("rec-a");

        apply("rec-b", D2, "NEW");

        assertThat(originals()).isEqualTo(before);
        assertServed(user, "KEEP", "NEW");
        // 확정 전 안전 제외도 새 ID로 바로 적용한다. 이 사용자의 화면은 원래 확정을 먼저 요구한다.
        assertThat(safety(staged).ingredients()).containsExactly("M");
        assertThat(context.read(staged)).isPresent();
        assertServed(merged, "M");
        assertServed(plain);
        assertThat(version(user)).isEqualTo(userVersion + 1);
        assertThat(events(user)).isEqualTo(1);
        // 제약이 없는 사용자는 건드리지 않는다.
        assertThat(version(plain)).isEqualTo(plainVersion);
        assertThat(events(plain)).isZero();
        // 새 ID로 상품 1을 제외한다.
        assertThat(open(user).get("cards").valueStream().map(card -> card.get("productId").asString())).doesNotContain("1");
        var body = json.valueToTree(context.read(user).orElseThrow()).toString();
        assertThat(body).contains("\"NEW\"").doesNotContain("\"OLD\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {"SP:SPLIT", "CH:MEANING_CHANGED", "RM:REMOVED", "ONE:NOT_CROSS_APPROVED", "MISS:MAPPING_MISSING",
            "UNKNOWN:SOURCE_ID_INACTIVE"})
    void unresolvedMeaningStopsOnlyThatUser(String example) throws Exception {
        String id = example.split(":")[0];
        apply("rec-a", D1, "OLD");
        String blocked = user(), normal = user();
        register(blocked, "DIRECT", D1, id);
        register(blocked, "CONFIRMED", D1, "KEEP");
        register(normal, "DIRECT", D1, "OLD");
        var opened = scope();
        assertThat(homeService.command(blocked, "SCOPE", opened).get("cards")).isNotEmpty();
        use(standard(), null);

        apply("rec-b", D2, "NEW");

        assertBlocked(blocked);
        assertThat(reason(blocked)).isEqualTo(example.split(":")[1]);
        // 전환 전 명령을 다시 보내도 저장된 카드를 돌려주지 않는다.
        assertUnavailable(() -> homeService.command(blocked, "SCOPE", opened));
        assertServed(normal, "NEW");
        // 이벤트에는 풀리지 않은 원본도 남겨 제약이 사라진 것으로 보이지 않게 한다.
        assertThat(db.queryForObject("SELECT payload->>'cannotEatSemanticIds' FROM preference.outbox_event WHERE aggregate_id=?",
                String.class, blocked)).contains(id, "KEEP");
    }

    @Test
    void unknownOriginAndBrokenSourceStayUnresolvedEvenAtFirstLoad() throws Exception {
        String unknown = user(), broken = user(), plain = user();
        register(unknown, "DIRECT", null, "KEEP");
        String key = register(broken, "CONFIRMED", D1, "KEEP");
        db.update("UPDATE preference.swipe_action SET status='CANCELLED',event_ord=NULL,committed_at=NULL WHERE action_id=?", key);
        apply("rec-a", D1, "KEEP");
        assertThat(reason(unknown)).isEqualTo("ORIGIN_UNKNOWN");
        assertThat(reason(broken)).isEqualTo("SOURCE_BROKEN");
        assertThat(safety(broken).ingredientReady()).isFalse();
        assertBlocked(unknown);
        assertServed(plain);
    }

    @Test
    void firstLoadWithoutConstraintsNeedsNoMapping() throws Exception {
        String plain = user();
        apply("rec-a", D1, "KEEP");
        assertServed(plain);
        assertThat(version(plain)).isEqualTo(0L);
    }

    // ---- 판 전체 오류 ----

    @ParameterizedTest
    @ValueSource(strings = {"HASH", "DRAFT", "OTHER_RELEASE", "INACTIVE_ITEM", "MISSING_FILE", "REVERSE_PAIR"})
    void wholeMappingErrorKeepsPreviousRelease(String failure) throws Exception {
        apply("rec-a", D1, "OLD");
        String user = user();
        register(user, "DIRECT", D1, "OLD");
        long version = version(user);
        var file = save("forward.json", "DRAFT".equals(failure) ? standard().put("status", "DRAFT") : standard());
        install(new IngredientMappings("MISSING_FILE".equals(failure) ? temp.resolve("none").toString() : file[0],
                "HASH".equals(failure) ? "0".repeat(64) : file[1],
                "REVERSE_PAIR".equals(failure) ? file[0] : "", "REVERSE_PAIR".equals(failure) ? file[1] : ""));

        publish("rec-b", "OTHER_RELEASE".equals(failure) ? D3 : D2, "INACTIVE_ITEM".equals(failure) ? "OLD" : "NEW");
        sync.refresh();

        assertThat(replicas.current().orElseThrow().version()).isEqualTo("rec-a");
        assertThat(version(user)).isEqualTo(version);
        assertThat(safety(user).ingredients()).containsExactly("OLD");
        // 다시 시작한 뒤 이전 판이 그대로 오면 그 판으로 계속 제공한다.
        apply("rec-a", D1, "OLD");
        assertServed(user, "OLD");
        assertThat(version(user)).isEqualTo(version);
    }

    @Test
    void failedRemapRollsBackReleaseProductsAndUsers() throws Exception {
        apply("rec-a", D1, "OLD");
        String first = user(), second = user();
        register(first, "DIRECT", D1, "OLD");
        register(second, "DIRECT", D1, "OLD");
        use(standard(), null);
        db.execute("ALTER TABLE preference.outbox_event ADD CONSTRAINT fail_remap CHECK (aggregate_id <> '" + second + "') NOT VALID");
        try {
            publish("rec-b", D2, "NEW");
            sync.refresh();
            assertThat(replicas.current().orElseThrow().version()).isEqualTo("rec-a");
            assertThat(home.products(List.of("1"), "rec-a")).hasSize(1);
            for (String user : List.of(first, second)) {
                assertThat(safety(user).ingredients()).containsExactly("OLD");
                assertThat(version(user)).isZero();
                assertThat(events(user)).isZero();
            }
        } finally {
            db.execute("ALTER TABLE preference.outbox_event DROP CONSTRAINT fail_remap");
        }
        sync.refresh();
        assertServed(first, "NEW");
        assertServed(second, "NEW");
    }

    // ---- 재료판 누락, 같은 items ----

    @Test
    void sameItemHashStillDetectsChangedAndRemovedRelease() throws Exception {
        String hash = publish("rec-a", D1, "KEEP");
        apply("rec-a", D1, "KEEP");
        String user = user(), plain = user();
        register(user, "DIRECT", D1, "KEEP");
        assertServed(user, "KEEP");

        // 대응표 없이 재료판만 바뀌었다. ID가 같아도 같은 의미로 보지 않는다.
        assertThat(publish("rec-b", D2, "KEEP")).isEqualTo(hash);
        apply("rec-b", D2, "KEEP");
        assertBlocked(user);
        assertThat(reason(user)).isEqualTo("MAPPING_UNAVAILABLE");
        assertServed(plain);

        // 필드가 없어지면 상품이 COMPLETE여도 검증된 것으로 보지 않는다.
        assertThat(publish("rec-c", null, "KEEP")).isEqualTo(hash);
        apply("rec-c", null, "KEEP");
        assertBlocked(user);
        assertThat(reason(user)).isEqualTo("RELEASE_UNKNOWN");
        assertServed(plain);

        apply("rec-d", D1, "KEEP");
        assertServed(user, "KEEP");
    }

    @Test
    void fillsReleaseMissingFromBeforeTheColumnButRejectsAnotherChange() throws Exception {
        apply("rec-a", D1, "KEEP");
        String user = user();
        register(user, "DIRECT", D1, "KEEP");
        db.update("UPDATE preference.catalog_replica_state SET ingredient_release_version=NULL");
        assertThat(safety(user).ingredientReady()).isFalse();
        index.publish(null);
        apply("rec-a", D1, "KEEP");
        assertServed(user, "KEEP");
        // 같은 추천판 이름으로 다른 재료판이 오면 받지 않는다.
        publish("rec-a", D2, "KEEP");
        index.publish(null);
        sync.refresh();
        assertThat(replicas.current().orElseThrow().ingredientRelease()).isEqualTo(D1);
    }

    @Test
    void revokedReleaseStopsSupplyAndReturnsWithTheSameResult() throws Exception {
        apply("rec-a", D1, "KEEP");
        String user = user();
        register(user, "CONFIRMED", D1, "KEEP");
        var before = originals();
        replicas.revoke("rec-a");
        index.publish(null);
        assertThat(reason(user)).isEqualTo("RELEASE_UNKNOWN");
        assertUnavailable(() -> open(user));
        assertThatThrownBy(() -> context.read(user)).isInstanceOf(CombinationContextService.NotReady.class);
        apply("rec-b", D1, "KEEP");
        assertServed(user, "KEEP");
        assertThat(originals()).isEqualTo(before);
    }

    // ---- 연속 전환, 보완, 복구 ----

    @Test
    void unresolvedAtSecondReleaseIsNotSolvedByTheNextMapping() throws Exception {
        apply("rec-a", D1, "OLD");
        String moved = user(), stuck = user();
        register(moved, "DIRECT", D1, "OLD");
        register(stuck, "DIRECT", D1, "MISS");
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        assertServed(moved, "NEW");
        assertBlocked(stuck);

        // 두 번째 대응표에는 같은 이름의 MISS가 있지만 d1의 MISS와 같은 의미라는 근거가 아니다.
        var next = mapping(D2, IDS2, D3, List.of("LAST", "MISS"));
        entry(next, "SAME_MEANING", "NEW", "LAST");
        entry(next, "SAME_MEANING", "MISS", "MISS");
        use(next, null);
        apply("rec-c", D3, "LAST");
        assertServed(moved, "LAST");
        assertBlocked(stuck);
        assertThat(reason(stuck)).isEqualTo("SOURCE_RELEASE_MISMATCH");

        // d3에서 d2로 되돌려도 d1의 미해결은 그대로다.
        apply("rec-d", D2, "NEW");
        assertServed(moved, "NEW");
        assertBlocked(stuck);
    }

    @Test
    void supplementedMappingRecoversOnlyUnresolvedUsers() throws Exception {
        apply("rec-a", D1, "OLD");
        String normal = user(), stuck = user();
        register(normal, "DIRECT", D1, "OLD");
        register(stuck, "DIRECT", D1, "MISS");
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        assertBlocked(stuck);
        long normalVersion = version(normal), stuckVersion = version(stuck);
        var applied = db.queryForList("SELECT i.* FROM preference.user_constraint_ingredient i JOIN preference.user_constraint c"
                + " USING(constraint_id) WHERE c.user_id=?", normal);

        var revised = standard();
        entry(revised, "SAME_MEANING", "MISS", "MISS");
        use(revised, null);
        apply("rec-b", D2, "NEW");

        assertServed(stuck, "MISS");
        assertThat(version(stuck)).isEqualTo(stuckVersion + 1);
        assertServed(normal, "NEW");
        assertThat(version(normal)).isEqualTo(normalVersion);
        assertThat(events(normal)).isEqualTo(1);
        assertThat(db.queryForList("SELECT i.* FROM preference.user_constraint_ingredient i JOIN preference.user_constraint c"
                + " USING(constraint_id) WHERE c.user_id=?", normal)).isEqualTo(applied);

        // 같은 파일로 다시 시작하면 아무도 바뀌지 않는다.
        use(revised, null);
        apply("rec-b", D2, "NEW");
        assertThat(version(stuck)).isEqualTo(stuckVersion + 1);
        assertThat(version(normal)).isEqualTo(normalVersion);
    }

    /** 대상판의 활성 재료가 빠진 보완 파일. 형식과 승인 해시는 맞다. */
    private ObjectNode incomplete(String missing) {
        var active = new ArrayList<>(IDS2);
        active.remove(missing);
        var root = mapping(D1, IDS1, D2, active);
        entry(root, "SAME_MEANING", "OLD", "NEW");
        entry(root, "SAME_MEANING", "MISS", "MISS");
        return root;
    }

    /** S1은 추천판 상품에 있고, KEEP은 상품에는 없지만 이미 적용한 사용자가 있다. */
    @ParameterizedTest
    @ValueSource(strings = {"S1", "KEEP"})
    void wrongSupplementForTheAppliedReleaseIsIgnoredAfterRestart(String missing) throws Exception {
        apply("rec-a", D1, "OLD");
        String normal = user(), stuck = user(), plain = user();
        register(normal, "DIRECT", D1, "OLD");
        register(normal, "CONFIRMED", D1, "KEEP");
        register(stuck, "DIRECT", D1, "MISS");
        use(standard(), null);
        apply("rec-b", D2, "NEW", "S1");
        long version = version(normal);

        use(incomplete(missing), null);
        // 첫 동기화 전에 들어온 등록에도 확인하지 않은 파일을 쓰지 않는다.
        String early = user(), late = user();
        register(early, "DIRECT", D1, "MISS");
        assertThat(safety(early).ingredientReady()).isFalse();
        sync.refresh();
        register(late, "DIRECT", D1, "MISS");

        for (String user : List.of(stuck, early, late)) assertBlocked(user);
        assertServed(normal, "KEEP", "NEW");
        assertThat(version(normal)).isEqualTo(version);
        assertServed(plain);

        var fixed = standard();
        entry(fixed, "SAME_MEANING", "MISS", "MISS");
        use(fixed, null);
        sync.refresh();
        for (String user : List.of(stuck, early, late)) assertServed(user, "MISS");
        assertServed(normal, "KEEP", "NEW");
        assertThat(version(normal)).isEqualTo(version);
    }

    @Test
    void unchangedResponseDoesNotRemapUntilRestart() throws Exception {
        apply("rec-a", D1, "OLD");
        String stuck = user();
        register(stuck, "DIRECT", D1, "MISS");
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        clearInvocations(api);
        var view = index.current();
        var fixed = standard();
        entry(fixed, "SAME_MEANING", "MISS", "MISS");
        save("forward.json", fixed);
        sync.refresh();
        // 떠 있는 동안 파일을 바꿔도 읽지 않고, 변경 없음 응답에서는 제약을 다시 판정하지 않는다.
        verify(api, times(1)).snapshot(anyString(), anyMap());
        verify(api, never()).copies(anyString(), anyMap());
        assertThat(index.current()).isSameAs(view);
        assertBlocked(stuck);
        use(fixed, null);
        // 대조를 건너뛰고 적용 함수만 부르면 새 대응표를 쓰지 않는다. 재시작 뒤 첫 동기화가 대조와 적용을 함께 한다.
        var state = replicas.current().orElseThrow();
        var report = transactions.execute(tx -> remap.remap(Optional.of(state),
                new CatalogRelease(state.version(), state.hash(), state.dictionary(), D2, Map.of(), List.of())));
        assertThat(report.changedUsers()).isZero();
        assertThat(safety(stuck).ingredientReady()).isFalse();
        sync.refresh();
        assertServed(stuck, "MISS");
    }

    /** D2→D3은 다음 전환용이고, D3→D4는 지금 판과 아무 관계가 없다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void mappingPlacedForALaterReleaseDoesNotStopSupply(boolean related) throws Exception {
        apply("rec-a", D2, "NEW");
        String user = user(), plain = user();
        register(user, "DIRECT", D2, "KEEP");
        use(related ? mapping(D2, IDS2, D3, List.of("LAST")) : mapping(D3, List.of("LAST"), D4, List.of("LAST")), null);
        apply("rec-a", D2, "NEW");
        assertServed(user, "KEEP");
        assertServed(plain);
        apply("rec-b", D2, "NEW");
        assertServed(user, "KEEP");
        replicas.revoke("rec-b");
        index.publish(null);
        apply("rec-c", D2, "NEW");
        assertServed(user, "KEEP");
        assertServed(plain);
    }

    @Test
    void registrationJudgedBeforeVerificationIsRetriedBySync() throws Exception {
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        use(standard(), null);
        String late = user();
        var written = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        var registration = CompletableFuture.runAsync(() -> transactions.executeWithoutResult(tx -> {
            db.queryForList("SELECT user_id FROM preference.user_preference WHERE user_id=? FOR UPDATE", late);
            replicas.holdCurrent();
            insert(late, "DIRECT", D1, "OLD");
            settlement.settle(late, 0);
            written.countDown();
            await(commit);
        }));
        await(written);
        var restarted = CompletableFuture.runAsync(sync::refresh);
        try {
            org.awaitility.Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> db.queryForObject(
                    "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock'", Integer.class) > 0);
        } finally {
            commit.countDown();
        }
        registration.get(10, TimeUnit.SECONDS);
        restarted.get(10, TimeUnit.SECONDS);
        sync.refresh();
        assertServed(late, "NEW");
    }

    @Test
    void conflictingRevisionStopsTheUserAndRecoversWithTheOldEvidence() throws Exception {
        apply("rec-a", D1, "OLD");
        String user = user();
        register(user, "DIRECT", D1, "OLD");
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        var changed = standard();
        ((ObjectNode) changed.at("/entries/1")).putArray("targetIds").add("MISS");
        use(changed, null);
        apply("rec-b", D2, "NEW");
        assertBlocked(user);
        assertThat(reason(user)).isEqualTo("EVIDENCE_CONFLICT");
        // 파일을 빼도 충돌을 잊고 다시 쓰지 않는다.
        use(null, null);
        apply("rec-b", D2, "NEW");
        assertBlocked(user);
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        assertServed(user, "NEW");
    }

    @Test
    void rollbackRestoresOldIdsAndNeedsReverseApprovalForNewOnes() throws Exception {
        apply("rec-a", D1, "OLD");
        String old = user(), added = user(), stuck = user();
        register(old, "DIRECT", D1, "MA");
        register(old, "CONFIRMED", D1, "MB");
        register(stuck, "DIRECT", D1, "SP");
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        assertServed(old, "M");
        register(added, "DIRECT", D2, "NEW");
        assertServed(added, "NEW");

        apply("rec-c", D1, "OLD");
        assertServed(old, "MA", "MB");
        assertServed(stuck, "SP");
        assertBlocked(added);
        assertThat(reason(added)).isEqualTo("REVERSE_APPROVAL_REQUIRED");

        var reverse = mapping(D2, IDS2, D1, IDS1);
        entry(reverse, "SAME_MEANING", "NEW", "OLD");
        use(standard(), reverse);
        apply("rec-c", D1, "OLD");
        assertServed(added, "OLD");
        assertServed(old, "MA", "MB");
    }

    /** 이미 옮긴 결과를 부정하는 보완표. 결과가 달라진 것과 나뉜 것 모두 앞의 결과를 다시 쓰면 안 된다. */
    private ObjectNode contradicting(String reason) {
        var root = standard();
        var entry = (ObjectNode) root.at("/entries/1");
        if ("SPLIT".equals(reason)) entry.put("relation", "SPLIT").putArray("targetIds").add("S1").add("S2");
        else entry.putArray("targetIds").add("MISS");
        return root;
    }

    @ParameterizedTest
    @ValueSource(strings = {"EVIDENCE_CONFLICT", "SPLIT"})
    void stoppedConstraintIsNotSolvedByTheNextMapping(String reason) throws Exception {
        apply("rec-a", D1, "OLD");
        String user = user(), moved = user();
        register(user, "DIRECT", D1, "OLD");
        register(moved, "DIRECT", D1, "KEEP");
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        use(contradicting(reason), null);
        apply("rec-b", D2, "NEW");
        assertThat(reason(user)).isEqualTo(reason);

        var next = mapping(D2, IDS2, D3, List.of("LAST", "KEEP"));
        entry(next, "SAME_MEANING", "NEW", "LAST");
        entry(next, "SAME_MEANING", "KEEP", "KEEP");
        use(next, null);
        apply("rec-b", D2, "NEW");
        assertBlocked(user);
        apply("rec-c", D3, "LAST");
        assertBlocked(user);
        assertThat(reason(user)).isEqualTo(reason);
        assertServed(moved, "KEEP");
        apply("rec-d", D2, "NEW");
        assertBlocked(user);

        // 멈춘 판의 대응표로 다시 판정해 앞의 결과와 맞을 때만 풀린다.
        use(standard(), null);
        apply("rec-d", D2, "NEW");
        assertServed(user, "NEW");
    }

    @Test
    void stoppedConstraintReturnsToTheRegisteredRelease() throws Exception {
        apply("rec-a", D1, "OLD");
        String user = user();
        register(user, "DIRECT", D1, "OLD");
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        use(contradicting("EVIDENCE_CONFLICT"), null);
        apply("rec-b", D2, "NEW");
        assertBlocked(user);
        apply("rec-c", D1, "OLD");
        assertServed(user, "OLD");
    }

    @Test
    void conflictFoundWhileRollingBackIsNotForgotten() throws Exception {
        apply("rec-a", D1, "OLD");
        String user = user();
        register(user, "DIRECT", D1, "OLD");
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        var ids3 = List.of("LAST", "OTHER");
        var next = mapping(D2, IDS2, D3, ids3);
        entry(next, "SAME_MEANING", "NEW", "LAST");
        use(next, null);
        apply("rec-c", D3, "LAST");
        assertServed(user, "LAST");

        var changed = mapping(D2, IDS2, D3, ids3);
        entry(changed, "SAME_MEANING", "NEW", "OTHER");
        use(changed, null);
        apply("rec-d", D2, "NEW");
        assertBlocked(user);
        assertThat(reason(user)).isEqualTo("EVIDENCE_CONFLICT");
        use(null, null);
        apply("rec-e", D3, "LAST");
        assertBlocked(user);
        use(next, null);
        apply("rec-e", D3, "LAST");
        assertServed(user, "LAST");
    }

    // ---- 재확인과 등록 ----

    @Test
    void patchAndReconfirmRecoverWithoutRewritingHistory() throws Exception {
        apply("rec-a", D1, "OLD");
        String direct = user(), swiped = user();
        register(direct, "DIRECT", D1, "SP");
        String key = register(swiped, "CONFIRMED", D1, "SP");
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        assertBlocked(direct);
        // 선택지가 아직 이전 판이면 재확인해도 또 다른 미해결이 되므로 받지 않는다.
        assertUnavailable(() -> profile.reconfirm(swiped, key, "S1"));
        ReflectionTestUtils.setField(options, "ingredientRelease", D2);

        profile.patch(direct, UUID.randomUUID(), revision(direct), new ProfilePatch(null, null, null, List.of("S1")));
        assertServed(direct, "S1");
        var ledger = db.queryForList("SELECT * FROM preference.swipe_action WHERE action_id=?", key);
        long before = version(swiped);
        assertThat(profile.reconfirm(swiped, key, "S1")).isTrue();
        assertServed(swiped, "S1");
        assertThat(version(swiped)).isEqualTo(before + 1);
        assertThat(profile.reconfirm(swiped, key, "S1")).isFalse();
        assertThat(db.queryForMap("SELECT target_id,status FROM preference.user_constraint WHERE constraint_id=?", key))
                .isEqualTo(Map.of("target_id", "SP", "status", "SUPERSEDED"));
        assertThat(db.queryForList("SELECT * FROM preference.swipe_action WHERE action_id=?", key).toString())
                .isEqualTo(ledger.toString());
    }

    @Test
    void savingTheShownProfileKeepsRemappedConstraint() throws Exception {
        apply("rec-a", D1, "OLD");
        String user = user();
        register(user, "DIRECT", D1, "OLD");
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        ReflectionTestUtils.setField(options, "ingredientRelease", D2);
        assertThat(profile.get(user).body().cannotEatIngredients()).extracting(i -> i.semanticId() + i.name())
                .containsExactly("NEW새이름");
        var before = originals();
        long version = version(user);
        profile.patch(user, UUID.randomUUID(), revision(user), new ProfilePatch("TWO", null, null, List.of("NEW")));
        assertThat(originals()).isEqualTo(before);
        assertThat(version(user)).isEqualTo(version);
    }

    @Test
    void savingTheShownListDoesNotConfirmASplitIngredient() throws Exception {
        apply("rec-a", D1, "OLD");
        String same = user(), renamed = user();
        db.update("UPDATE preference.user_constraint SET display_name='유지' WHERE constraint_id=?",
                register(same, "DIRECT", D1, "KEEP"));
        register(renamed, "DIRECT", D1, "KEEP");
        var root = mapping(D1, IDS1, D2, IDS2);
        entry(root, "SPLIT", "KEEP", "KEEP", "S2");
        use(root, null);
        apply("rec-b", D2, "S2");
        ReflectionTestUtils.setField(options, "ingredientRelease", D2);
        var before = originals();

        // 가족 수만 바꾸면서 조회한 목록을 그대로 보낸다. 다시 고른 것과 구분할 수 없으므로 확인으로 보지 않는다.
        var shown = profile.get(same).body().cannotEatIngredients().stream().map(i -> i.semanticId()).toList();
        assertThat(shown).containsExactly("KEEP");
        profile.patch(same, UUID.randomUUID(), revision(same), new ProfilePatch("TWO", null, null, shown));
        assertThat(originals()).isEqualTo(before);
        assertBlocked(same);
        assertThat(reason(same)).isEqualTo("SPLIT");

        // 이름이 다르면 새로 고른 재료다. 추가하되 확인하지 못한 원본도 남긴다.
        profile.patch(renamed, UUID.randomUUID(), revision(renamed), new ProfilePatch(null, null, null, List.of("KEEP")));
        assertThat(safety(renamed).ingredients()).containsExactly("KEEP");
        assertBlocked(renamed);

        // 다른 재료로 다시 고르면 바뀐다.
        profile.patch(same, UUID.randomUUID(), revision(same), new ProfilePatch(null, null, null, List.of("S1")));
        assertServed(same, "S1");
    }

    @Test
    void savingTheShownListWithOlderOptionsKeepsTheSameIngredient() throws Exception {
        apply("rec-a", D1, "OLD");
        String user = user(), both = user();
        register(user, "DIRECT", D1, "OLD");
        register(both, "DIRECT", D1, "OLD");
        register(both, "DIRECT", D1, "NEW");
        // 선택지는 D1에 남아 있다. D1의 NEW는 D2에서 M이고, 화면의 NEW는 D1의 OLD다.
        var root = mapping(D1, List.of("OLD", "NEW"), D2, List.of("NEW", "M"));
        entry(root, "SAME_MEANING", "OLD", "NEW");
        entry(root, "SAME_MEANING", "NEW", "M");
        use(root, null);
        apply("rec-b", D2, "NEW");
        var before = originals();
        assertThat(profile.get(user).body().cannotEatIngredients()).extracting(i -> i.semanticId()).containsExactly("NEW");

        profile.patch(user, UUID.randomUUID(), revision(user), new ProfilePatch("TWO", null, null, List.of("NEW")));
        assertThat(originals()).isEqualTo(before);
        assertServed(user, "NEW");

        // M을 뺀 것인지 D1의 NEW(M)를 남긴 것인지 알 수 없으므로 어느 쪽으로도 저장하지 않는다.
        assertThat(safety(both).ingredients()).containsExactly("M", "NEW");
        assertUnavailable(() -> profile.patch(both, UUID.randomUUID(), revision(both),
                new ProfilePatch(null, null, null, List.of("NEW"))));
        assertThat(originals()).isEqualTo(before);
        assertServed(both, "M", "NEW");
    }

    /** D1의 KEEP은 D2에서 NEW, D1의 NEW는 D2에서 M이다. 선택지는 아직 D1이라 NEW가 두 가지 뜻을 가진다. */
    @Test
    void addingAnIngredientWithOlderOptionsNeverDropsIt() throws Exception {
        apply("rec-a", D1, "KEEP");
        String user = user();
        register(user, "DIRECT", D1, "KEEP");
        var root = mapping(D1, List.of("KEEP", "NEW"), D2, List.of("NEW", "M"));
        entry(root, "SAME_MEANING", "KEEP", "NEW");
        entry(root, "SAME_MEANING", "NEW", "M");
        use(root, null);
        apply("rec-b", D2, "NEW");
        var before = originals();

        assertUnavailable(() -> profile.patch(user, UUID.randomUUID(), revision(user),
                new ProfilePatch("TWO", null, null, List.of("KEEP", "NEW"))));
        assertThat(originals()).isEqualTo(before);
        assertThat(profiles.find(user).orElseThrow().band()).isEqualTo("ONE");
        // 재료를 건드리지 않는 수정은 막지 않는다.
        profile.patch(user, UUID.randomUUID(), revision(user), new ProfilePatch("TWO", null, null, null));
        assertServed(user, "NEW");
    }

    @Test
    void screenOpenedBeforeTheSwitchCannotOverwriteAStoppedIngredient() throws Exception {
        apply("rec-a", D1, "OLD");
        String user = user(), same = user();
        register(user, "DIRECT", D1, "OLD");
        register(same, "DIRECT", D1, "KEEP");
        long unchanged = revision(same);
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        long opened = revision(user);
        var shown = profile.get(user).body().cannotEatIngredients().stream().map(i -> i.semanticId()).toList();
        assertThat(shown).containsExactly("NEW");

        var next = mapping(D2, IDS2, D3, List.of("KEEP", "NEW", "S2"));
        entry(next, "SPLIT", "NEW", "NEW", "S2");
        entry(next, "SAME_MEANING", "KEEP", "KEEP");
        use(next, null);
        apply("rec-c", D3, "S2");
        ReflectionTestUtils.setField(options, "ingredientRelease", D3);
        var before = originals();
        assertThatThrownBy(() -> profile.patch(user, UUID.randomUUID(), opened, new ProfilePatch("TWO", null, null, shown)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.VERSION_CONFLICT));
        assertThat(originals()).isEqualTo(before);
        assertBlocked(user);
        // 보이는 재료가 그대로인 사용자의 화면은 계속 쓸 수 있고, 같은 판을 다시 적용해도 버전은 오르지 않는다.
        assertThat(revision(same)).isEqualTo(unchanged);
        long current = revision(user);
        use(next, null);
        apply("rec-c", D3, "S2");
        assertThat(revision(user)).isEqualTo(current);
    }

    @Test
    void ingredientChangeWaitsWhileTheReleaseIsRevoked() throws Exception {
        apply("rec-a", D1, "OLD");
        String user = user();
        register(user, "DIRECT", D1, "OLD");
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        var before = originals();
        // 철회하면 화면의 NEW가 원본 OLD로 바뀌어 보인다. 그 전에 연 화면의 NEW를 새 선택으로 읽지 않는다.
        replicas.revoke("rec-b");
        index.publish(null);
        assertUnavailable(() -> profile.patch(user, UUID.randomUUID(), revision(user),
                new ProfilePatch(null, null, null, List.of("NEW"))));
        assertThat(originals()).isEqualTo(before);
        apply("rec-c", D2, "NEW");
        assertServed(user, "NEW");
    }

    @Test
    void onboardingRecordsTheReviewedReleaseAndAppliesIt() throws Exception {
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        String user = UUID.randomUUID().toString();
        onboarding.complete(user, UUID.randomUUID(), new OnboardingRequest("FAMILY", List.of("SOLO"),
                new OnboardingRequest.Allergy(true, List.of(), List.of()), List.of("KEEP"), "ONE", "DAILY", List.of("KOREAN")));
        assertThat(db.queryForObject("SELECT mapping_dictionary_version FROM preference.user_constraint WHERE user_id=?",
                String.class, user)).isEqualTo(D1);
        assertServed(user, "KEEP");
    }

    @Test
    void lateRegistrationFromPreviousReleaseIsMappedToTheCurrentOne() throws Exception {
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        String mapped = user(), unmapped = user();
        register(mapped, "PENDING", D1, "OLD");
        register(unmapped, "PENDING", D1, "SP");
        assertServed(mapped, "NEW");
        assertBlocked(unmapped);
    }

    @Test
    void swipeExclusionKeepsTheReleaseItWasShownWith() throws Exception {
        apply("rec-a", D1, "OLD");
        String user = user();
        var opened = open(user);
        var card = opened.at("/cards/0");
        assertThat(card.get("productId").asString()).isEqualTo("1");
        homeService.command(user, "IMPRESSION", new HomeCommand.Impression(UUID.randomUUID().toString(),
                opened.get("sessionId").asString(), opened.get("scopeGeneration").asString(), "0",
                card.get("cardToken").asString(), "2026-12-28T01:00:00Z"));
        swipe.execute(user, SwipeCommand.Operation.FEEDBACK, new SwipeCommand(UUID.randomUUID().toString(),
                opened.get("sessionId").asString(), opened.get("scopeGeneration").asString(), "0",
                Long.toString(home.state(user).revision()), card.get("cardToken").asString(), "1", null, null,
                SwipeCommand.Reason.CANNOT_EAT, List.of("OLD"), null, null));
        assertThat(db.queryForMap("SELECT target_id,mapping_dictionary_version FROM preference.user_constraint WHERE user_id=?", user))
                .isEqualTo(Map.of("target_id", "OLD", "mapping_dictionary_version", D1));
        assertThat(safety(user).ingredients()).containsExactly("OLD");
        use(standard(), null);
        apply("rec-b", D2, "NEW");
        assertThat(safety(user).ingredients()).containsExactly("NEW");
    }

    // ---- 카드, 행동 신호 ----

    @Test
    void switchDiscardsPreparedCardsButKeepsExposureAndBehaviour() throws Exception {
        apply("rec-a", D1, "OLD");
        String changed = user(), same = user();
        register(changed, "DIRECT", D1, "OLD");
        register(same, "DIRECT", D1, "KEEP");
        var opened = open(changed);
        open(same);
        homeService.command(changed, "IMPRESSION", new HomeCommand.Impression(UUID.randomUUID().toString(),
                opened.get("sessionId").asString(), opened.get("scopeGeneration").asString(), "0",
                opened.at("/cards/0/cardToken").asString(), "2026-12-28T01:00:00Z"));
        db.update("INSERT INTO preference.preference_checkpoint(user_id,preference_epoch,through_event_ord,through_change_ord,"
                + "authority_revision,format_version,state) VALUES (?,0,0,0,5,1,'{}')", changed);
        var checkpoint = db.queryForMap("SELECT * FROM preference.preference_checkpoint WHERE user_id=?", changed).toString();
        long journal = db.queryForObject("SELECT count(*) FROM preference.preference_change_journal", Long.class);
        var kept = slots(same);
        use(standard(), null);

        apply("rec-b", D2, "NEW");

        assertThat(slots(changed)).startsWith("true:EXPOSED").allMatch(slot -> slot.startsWith("true") || slot.equals("false:INVALIDATED"));
        // 유효 ID가 그대로인 사용자의 카드는 이 단계에서 버리지 않는다.
        assertThat(slots(same)).isEqualTo(kept);
        assertThat(db.queryForMap("SELECT * FROM preference.preference_checkpoint WHERE user_id=?", changed).toString()).isEqualTo(checkpoint);
        assertThat(db.queryForObject("SELECT count(*) FROM preference.preference_change_journal", Long.class)).isEqualTo(journal);
    }

    private List<String> slots(String user) {
        return db.queryForList("""
                SELECT (l.exposed_at IS NOT NULL)||':'||l.slot_state FROM preference.swipe_slot l
                  JOIN preference.swipe_session s USING(session_id) WHERE s.user_id=? ORDER BY l.slot_no
                """, String.class, user);
    }

    // ---- 탈퇴, Reset, 경합 ----

    @Test
    void withdrawnUsersAndPreviousEpochsAreNeverRemapped() throws Exception {
        apply("rec-a", D1, "OLD");
        String blocked = user(), done = user(), reset = user();
        for (String user : List.of(blocked, done)) register(user, "DIRECT", D1, "SP");
        register(reset, "CONFIRMED", D1, "SP");
        register(reset, "DIRECT", D1, "OLD");
        db.update("INSERT INTO preference.privacy_operation VALUES (?,?,'life','BLOCKED',now(),null)", blocked, blocked);
        db.update("INSERT INTO preference.privacy_operation VALUES (?,?,'life','LOCAL_DONE',now(),now())", done, done);
        resets.reset(reset, new ResetRequest(UUID.randomUUID().toString(), "0"));
        var applied = db.queryForList("SELECT * FROM preference.user_constraint_ingredient ORDER BY constraint_id").toString();
        use(standard(), null);
        var survey = remap.survey(D2);
        assertThat(survey.excludedUsers()).isEqualTo(2);
        assertThat(survey.unresolvedUsers()).isZero();
        assertThat(db.queryForList("SELECT * FROM preference.user_constraint_ingredient ORDER BY constraint_id").toString()).isEqualTo(applied);

        apply("rec-b", D2, "NEW");

        assertServed(reset, "NEW");
        for (String user : List.of(blocked, done)) {
            assertThat(events(user)).isZero();
            assertThat(db.queryForObject("""
                    SELECT target_release FROM preference.user_constraint_ingredient JOIN preference.user_constraint
                     USING(constraint_id) WHERE user_id=?
                    """, String.class, user)).isEqualTo(D1);
        }
    }

    @Test
    void switchWaitsForRegistrationInProgressAndIncludesIt() throws Exception {
        apply("rec-a", D1, "OLD");
        use(standard(), null);
        publish("rec-b", D2, "NEW");
        String late = user();
        var written = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        var registration = CompletableFuture.runAsync(() -> transactions.executeWithoutResult(tx -> {
            db.queryForList("SELECT user_id FROM preference.user_preference WHERE user_id=? FOR UPDATE", late);
            replicas.holdCurrent();
            insert(late, "DIRECT", D1, "OLD");
            settlement.settle(late, 0);
            written.countDown();
            await(commit);
        }));
        await(written);
        var switching = CompletableFuture.runAsync(sync::refresh);
        try {
            org.awaitility.Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> db.queryForObject(
                    "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock'", Integer.class) > 0);
            assertThat(replicas.current().orElseThrow().version()).isEqualTo("rec-a");
        } finally {
            commit.countDown();
        }
        registration.get(10, TimeUnit.SECONDS);
        switching.get(10, TimeUnit.SECONDS);
        assertThat(replicas.current().orElseThrow().version()).isEqualTo("rec-b");
        assertServed(late, "NEW");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** 전환이 먼저 끝나 버전이 올랐으면 화면처럼 다시 조회해 저장한다. */
    private void chooseKeep(String user) {
        var change = new ProfilePatch(null, null, null, List.of("KEEP"));
        try {
            profile.patch(user, UUID.randomUUID(), 1, change);
        } catch (BusinessException e) {
            assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.VERSION_CONFLICT);
            profile.patch(user, UUID.randomUUID(), revision(user), change);
        }
    }

    /** 순서를 정하지 않고 겹쳐도 끝난 뒤에는 모두 적용판 기준이어야 한다. */
    @RepeatedTest(3)
    void profileResetWithdrawalAndSwitchLeaveNoOldId() throws Exception {
        apply("rec-a", D1, "OLD");
        use(standard(), null);
        publish("rec-b", D2, "NEW");
        var users = new TreeMap<String, Consumer<String>>();
        for (int i = 0; i < 3; i++) {
            users.put(user(), user -> register(user, "STAGED_SAFETY", D1, "MA"));
            users.put(user(), this::chooseKeep);
            users.put(user(), user -> resets.reset(user, new ResetRequest(UUID.randomUUID().toString(), "0")));
            users.put(user(), user -> transactions.executeWithoutResult(tx -> {
                db.queryForList("SELECT user_id FROM preference.user_preference WHERE user_id=? FOR UPDATE", user);
                db.update("INSERT INTO preference.privacy_operation VALUES (?,?,'life','BLOCKED',now(),null)", user, user);
            }));
        }
        users.keySet().forEach(user -> {
            register(user, "DIRECT", D1, "OLD");
            register(user, "CONFIRMED", D1, "MB");
        });
        var start = new CountDownLatch(1);
        var work = new ArrayList<CompletableFuture<Void>>();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(6);
        try {
            users.forEach((user, action) -> work.add(CompletableFuture.runAsync(() -> {
                await(start);
                action.accept(user);
            }, pool)));
            work.add(0, CompletableFuture.runAsync(() -> {
                await(start);
                sync.refresh();
            }, pool));
            start.countDown();
            for (var each : work) each.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        // 잠금 경합으로 물러난 전환은 다음 동기화가 마무리한다.
        sync.refresh();
        assertThat(replicas.current().orElseThrow().version()).isEqualTo("rec-b");
        for (String user : users.keySet()) {
            if (profiles.find(user).isEmpty()) continue;
            assertThat(safety(user).ready()).isTrue();
            assertThat(Set.of("KEEP", "NEW", "M")).containsAll(safety(user).ingredients());
        }
    }

    @Test
    void schemaRejectsUnverifiableEvidence() throws Exception {
        apply("rec-a", D1, "OLD");
        String key = register(user(), "DIRECT", D1, "OLD");
        assertThatThrownBy(() -> db.update("UPDATE preference.catalog_replica_state SET ingredient_release_version='d1'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> db.update("UPDATE preference.user_constraint_ingredient SET evidence='guess'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> db.update("UPDATE preference.user_constraint_ingredient SET target_id='NEW'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        db.update("DELETE FROM preference.user_constraint WHERE constraint_id=?", key);
        assertThat(db.queryForObject("SELECT count(*) FROM preference.user_constraint_ingredient", Integer.class)).isZero();
    }
}
