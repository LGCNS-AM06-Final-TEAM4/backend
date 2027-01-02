package com.yorijori.preference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.yorijori.common.event.EventEnvelope;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.repository.ResetRepository;
import com.yorijori.preference.repository.SwipeRepository;
import com.yorijori.preference.service.ActivityService;
import com.yorijori.preference.service.WithdrawalService;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.awaitility.core.ThrowingRunnable;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** EVT-001 수신과 EVT-007 발행을 실제 PostgreSQL·Valkey로 확인한다. Identity가 보내는 메시지는 같은 형식으로 흉내 낸다. */
@SpringBootTest(properties = {
        "events.enabled=true", "events.retry-delay=100ms", "events.outbox.poll-delay=100ms",
        "preference.home.approved-dictionary=d1", "preference.home.approved-safety-metadata=v1", "INTERNAL_API_KEY=test-only",
        "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.datasource.password=test-only", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class WithdrawalPostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");
    @Container @ServiceConnection(name = "redis")
    static final GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1").withExposedPorts(6379);

    private static final String EVENTS = "identity-events";
    private static final String RESULTS = "withdrawal-results";
    private static final String DEAD = "identity-events:preference-service:dead";
    private static final String ONBOARDING = """
            {"shoppingType":"FAMILY","shoppingSituations":["SOLO"],"householdSize":"THREE_FOUR",
             "cookingFrequency":"WEEKLY_3_5","favoriteFoodIds":["KOREAN"],"cannotEatSemanticIds":[],
             "allergy":{"none":false,"allergenCodes":["MILK"],"customAllergens":[]}}
            """;
    private static final List<String> USER_TABLES = List.of("user_preference", "onboarding", "user_constraint",
            "wishlist", "wishlist_event", "command_receipt", "preference_change_journal", "general_activity_day",
            "product_day_contribution", "preference_checkpoint", "user_pantry_item", "pantry_input_entry",
            "user_guide_history", "swipe_session", "swipe_action", "recommendation_snapshot");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired StringRedisTemplate redis;
    @Autowired JsonMapper json;
    @Autowired TransactionTemplate tx;
    @Autowired WithdrawalService service;
    @Autowired ActivityService activity;
    @Autowired ResetRepository resets;
    @Autowired HomeRepository home;
    @Autowired SwipeRepository swipes;
    @Autowired @Qualifier("eventWorkers") SmartLifecycle workers;

    private final String user = key();
    private final String request = key();
    private final String event = key();

    private static String key() { return UUID.randomUUID().toString(); }

    @BeforeEach
    void catalog() {
        // 운영 표준 목록과 섞이지 않게 이 테스트의 사전만 쓴다.
        db.update("DELETE FROM preference.pantry_item WHERE dictionary_version='pantry-v1'");
        db.update("""
                INSERT INTO preference.catalog_replica_state(catalog_version,dictionary_version,manifest_hash)
                VALUES ('v1','d1','h') ON CONFLICT DO NOTHING
                """);
        db.update("""
                INSERT INTO preference.product_snapshot(product_id,name,catalog_version,source_revision,
                    list_price_krw,price_krw,is_sold_out,source_payload)
                VALUES (?,'food','v1',1,2000,1200,false,'{"categoryId":"food"}')
                """, user);
    }

    // ---- 수신과 발행

    @Test
    void withdrawalWithoutPreferenceDataIsBlockedThenReported() {
        send();

        var result = awaitResult("DONE");
        assertThat(result).containsEntry("eventType", "WithdrawalProcessed")
                .containsEntry("aggregateType", "withdrawal_request").containsEntry("aggregateId", request)
                .containsEntry("aggregateRevision", "2").containsEntry("schemaVersion", "evt-007.v1");
        var payload = json.readTree((String) result.get("payload"));
        assertThat(payload.propertyNames())
                .containsExactlyInAnyOrder("requestId", "serviceName", "status", "errorCode", "processedAt");
        assertThat(payload.path("requestId").asString()).isEqualTo(request);
        assertThat(payload.path("serviceName").asString()).isEqualTo("preference-service");
        assertThat(payload.path("errorCode").isNull()).isTrue();
        assertThat(db.queryForObject("""
                SELECT completed_at=?::timestamptz AND blocked_at<=completed_at FROM preference.privacy_operation
                 WHERE withdrawal_request_id=? AND user_id=? AND source_lifecycle_key=? AND state='LOCAL_DONE'
                """, Boolean.class, payload.path("processedAt").asString(), request, user, user)).isTrue();
        assertThat(inbox(event)).isOne();
        // 빈 사용자 행은 첫 저장과 줄을 세우려고 만든 것이다.
        assertThat(count("user_preference")).isOne();
        assertThat(count("onboarding")).isZero();
    }

    @Test
    void existingConstraintEventsAreNeverPublished() throws Exception {
        onboard(user, key(), 200);
        send();
        awaitResult("DONE");

        assertThat(db.queryForObject("SELECT count(*) FROM preference.outbox_event WHERE aggregate_id=? "
                + "AND event_type='EVT-003' AND published_at IS NULL AND attempt_count=0", Integer.class, user)).isOne();
        assertThat(redis.hasKey("preference-events")).isFalse();
        assertThat(events(RESULTS)).allMatch(e -> "WithdrawalProcessed".equals(e.get("eventType")));
    }

    @Test
    void profileChangesAreAcknowledgedWithoutHolding() {
        var other = envelope(key(), payload(request, user, user));
        other.put("eventType", "ProfileChanged");
        redis.opsForStream().add(EVENTS, other);
        send();
        awaitResult("DONE");
        eventually(() -> assertThat(redis.opsForStream().pending(EVENTS, "preference-service").getTotalPendingMessages())
                .isZero());
        assertThat(dead(other.get("eventId"))).isEmpty();
    }

    // ---- 격리

    @ParameterizedTest
    @ValueSource(strings = {"no-request", "null-request", "blank-request", "long-request", "number-request",
            "no-user", "spaced-user", "comma-user", "long-user", "no-lifecycle", "other-lifecycle", "other-aggregate",
            "no-time", "bad-time", "schema", "duplicate-field"})
    void invalidEventIsQuarantinedAndNextIsProcessed(String broken) {
        var body = payload(request, user, user);
        var fields = envelope(event, body);
        switch (broken) {
            case "no-request" -> body.remove("requestId");
            case "null-request" -> body.put("requestId", null);
            case "blank-request" -> body.put("requestId", " ");
            case "long-request" -> body.put("requestId", "r".repeat(65));
            case "number-request" -> body.put("requestId", 12);
            case "no-user" -> body.remove("userId");
            case "spaced-user" -> same(body, fields, "a b");
            case "comma-user" -> same(body, fields, "a,b");
            case "long-user" -> body.put("userId", "u".repeat(65));
            case "no-lifecycle" -> body.remove("lifecycleKey");
            case "other-lifecycle" -> body.put("lifecycleKey", key());
            case "other-aggregate" -> fields.put("aggregateId", key());
            case "no-time" -> body.remove("withdrawnAt");
            case "bad-time" -> body.put("withdrawnAt", "어제");
            case "schema" -> fields.put("schemaVersion", "2");
            default -> { }
        }
        String text = json.writeValueAsString(body);
        fields.put("payload", broken.equals("duplicate-field")
                ? text.replaceFirst("\\{", "{\"userId\":\"" + key() + "\",") : text);
        redis.opsForStream().add(EVENTS, fields);
        String next = key(), nextRequest = key();
        send(key(), nextRequest, next);

        eventually(() -> assertThat(state(nextRequest)).isEqualTo("LOCAL_DONE"));
        assertThat(dead(event)).hasSize(1);
        assertThat((String) dead(event).get(0).get("error")).doesNotContain(user);
        assertThat(inbox(event)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM preference.privacy_operation WHERE user_id=?",
                Integer.class, user)).isZero();
        assertThat(count("user_preference")).isZero();
        assertThat(results(request)).isEmpty();
    }

    private void same(Map<String, Object> body, Map<String, String> fields, String id) {
        body.put("userId", id);
        body.put("lifecycleKey", id);
        fields.put("aggregateId", id);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void requestThatContradictsExistingRecordIsQuarantined(boolean sameRequest) {
        send();
        awaitResult("DONE");
        String second = key(), otherUser = key();
        if (sameRequest) send(second, request, otherUser);
        else send(second, key(), user);

        eventually(() -> assertThat(dead(second)).hasSize(1));
        assertThat(db.queryForMap("SELECT user_id,state FROM preference.privacy_operation WHERE withdrawal_request_id=?",
                request)).containsEntry("user_id", user).containsEntry("state", "LOCAL_DONE");
        assertThat(db.queryForObject("SELECT count(*) FROM preference.user_preference WHERE user_id=?",
                Integer.class, otherUser)).isZero();
        assertThat(results(request)).hasSize(1);
    }

    // ---- 접근 차단과 보존

    @Test
    void everyUserApiIsClosedEvenForSucceededCommandsAndDataIsKept() throws Exception {
        String other = key();
        onboard(other, key(), 200);
        String onboarding = key(), wish = key(), seasoning = key(), patch = key(), reset = key();
        onboard(user, onboarding, 200);
        assertThat(status(wish(wish, "0"))).isEqualTo(200);
        assertThat(status(seasoning(seasoning))).isEqualTo(200);
        assertThat(status(patch(patch))).isEqualTo(200);
        assertThat(status(reset(reset))).isEqualTo(200);
        assertThat(status(wish(key(), "1"))).isEqualTo(200);
        home.ensureGuide(user, "HOME_INTRO");
        var mine = rows(user);
        var others = rows(other);
        var shared = shared();

        send();
        awaitResult("DONE");

        assertThat(rows(user)).isEqualTo(mine);
        assertThat(rows(other)).isEqualTo(others);
        assertThat(shared()).isEqualTo(shared);
        assertThat(status(get("/api/v1/preferences/me").header("X-User-Id", other))).isEqualTo(200);
        assertThat(mine.values()).allSatisfy(rows -> assertThat(rows).doesNotContain(other));

        onboard(user, onboarding, 401);
        assertThat(status(wish(wish, "0"))).isEqualTo(401);
        assertThat(status(seasoning(seasoning))).isEqualTo(401);
        assertThat(status(patch(patch))).isEqualTo(404);
        assertThat(status(reset(reset))).isEqualTo(403);
        var swipe = json.createObjectNode().put("commandId", key()).put("sessionId", user).put("scopeGeneration", "0")
                .put("epoch", "1").put("expectedAuthorityRevision", "0").put("cardToken", "t").put("productId", user)
                .put("direction", "RIGHT");
        assertThat(status(body(post("/api/v1/home/swipes"), swipe))).isEqualTo(401);
        var guide = json.createObjectNode().put("commandId", key()).put("claimToken", key()).put("action", "SHOWN");
        assertThat(status(body(put("/api/v1/home/guides/HOME_INTRO"), guide))).isEqualTo(401);
        for (String path : List.of("/api/v1/home/categories", "/api/v1/home/unlock-status", "/api/v1/home/daily-summary",
                "/api/v1/home/cards?sessionId=s&scopeGeneration=0",
                "/api/v1/home/products?sessionId=s&scopeGeneration=0&epoch=1&snapshotVersion=0&anchorProductId=p",
                "/api/v1/preferences/me/seasonings", "/api/v1/wishes/status?productIds=" + user)) {
            assertThat(status(get(path))).as(path).isEqualTo(401);
        }
        assertThat(status(get("/api/v1/wishes").header("Preference-Epoch", "1"))).isEqualTo(401);
        assertThat(status(get("/api/v1/preferences/me"))).isEqualTo(404);
        for (String path : List.of("/internal/v1/users/" + user + "/onboarding-status",
                "/internal/v1/users/" + user + "/allergens",
                "/internal/v1/preferences/users/" + user + "/combination-context")) {
            assertThat(status(get(path).header("X-Internal-Key", "test-only"))).as(path).isEqualTo(404);
        }
        assertThat(rows(user)).isEqualTo(mine);
    }

    @Test
    void rejoinedAccountStartsEmpty() throws Exception {
        onboard(user, key(), 200);
        home.ensureGuide(user, "HOME_INTRO");
        db.update("UPDATE preference.user_guide_history SET shown_at=now(),terminal_action='COMPLETED',terminal_at=now() "
                + "WHERE user_id=?", user);
        send();
        awaitResult("DONE");
        String rejoined = key(); // Identity는 같은 소셜 계정이라도 새 userId를 발급한다

        var status = json.readTree(mvc.perform(get("/internal/v1/users/{id}/onboarding-status", rejoined)
                .header("X-Internal-Key", "test-only")).andReturn().getResponse().getContentAsByteArray());
        assertThat(status.at("/data/onboardingCompleted").asBoolean(true)).isFalse();
        onboard(rejoined, key(), 200);
        assertThat(home.guide(rejoined, "HOME_INTRO")).isEmpty();
        home.ensureGuide(rejoined, "HOME_INTRO");
        assertThat(home.guide(rejoined, "HOME_INTRO").orElseThrow().terminal()).isNull();
        assertThat(home.guide(user, "HOME_INTRO").orElseThrow().terminal()).isEqualTo("COMPLETED");
        assertThat(db.queryForObject("SELECT count(*) FROM preference.wishlist WHERE user_id=?", Integer.class, rejoined))
                .isZero();
        onboard(user, key(), 401);
    }

    // ---- 실패와 복구

    @ParameterizedTest
    @CsvSource({
            "privacy_operation, UPDATE, 23514, DATA_INTEGRITY_ERROR",
            "outbox_event,      INSERT, 23514, DATA_INTEGRITY_ERROR",
            "inbox_event,       INSERT, P0001, WITHDRAWAL_PROCESS_FAILED"})
    void permanentFailureKeepsBlockReportsFailedAndResendCompletes(String table, String action, String state,
                                                                   String errorCode) throws Exception {
        onboard(user, key(), 200);
        try (var ignored = failOn(table, action, state)) {
            send();
            var payload = json.readTree((String) awaitResult("FAILED").get("payload"));
            assertThat(payload.path("errorCode").asString()).isEqualTo(errorCode);
            // LOCAL_DONE, inbox, DONE outbox는 함께 되돌아가고 앞서 커밋한 차단만 남는다.
            assertThat(state(request)).isEqualTo("BLOCKED");
            assertThat(inbox(event)).isZero();
            assertThat(results(request)).hasSize(1);
            assertThat(status(get("/api/v1/preferences/me/seasonings"))).isEqualTo(401);
        }
        assertThat(dead(event)).isEmpty();

        send(); // Identity는 FAILED를 받으면 같은 eventId로 다시 보낸다
        awaitResult("DONE");
        assertThat(state(request)).isEqualTo("LOCAL_DONE");
        assertThat(inbox(event)).isOne();
    }

    @Test
    void outageIsRetriedAfterRestartWithoutReportingFailure() throws Exception {
        try (var ignored = failOn("privacy_operation", "UPDATE", "40001")) {
            send();
            eventually(() -> assertThat(state(request)).isEqualTo("BLOCKED"));
            Thread.sleep(1_000); // max-attempts(5) × retry-delay(100ms)를 넘겨도 격리하지 않는다
            assertThat(status(get("/api/v1/preferences/me/seasonings"))).isEqualTo(401);
            workers.stop();
        } finally {
            if (!workers.isRunning()) workers.start();
        }
        awaitResult("DONE");
        assertThat(results(request)).hasSize(1);
        assertThat(dead(event)).isEmpty();
    }

    @Test
    void lockTimeoutIsTreatedAsOutage() throws Exception {
        db.update("INSERT INTO preference.user_preference(user_id) VALUES (?)", user);
        tx.executeWithoutResult(status -> {
            db.queryForObject("SELECT user_id FROM preference.user_preference WHERE user_id=? FOR UPDATE", String.class, user);
            var pool = Executors.newSingleThreadExecutor();
            try {
                var attempt = pool.submit(() -> service.handle(EventEnvelope.from(envelope(event, payload(request, user, user)))));
                assertThatThrownBy(() -> attempt.get(10, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(TransientDataAccessException.class);
            } finally {
                pool.shutdownNow();
            }
        });
        assertThat(state(request)).isNull();
        send();
        awaitResult("DONE");
    }

    @Test
    void unsavedBlockIsQuarantinedWithoutResultAndRepublishRecovers() throws Exception {
        try (var ignored = failOn("privacy_operation", "INSERT", "P0001")) {
            send();
            eventually(() -> assertThat(dead(event)).hasSize(1));
        }
        assertThat(state(request)).isNull();
        assertThat(inbox(event)).isZero();
        assertThat(results(request)).isEmpty(); // Identity는 응답이 없는 서비스에 다시 보내지 않으므로 운영자가 재발행한다
        send();
        awaitResult("DONE");
    }

    @Test
    void duplicatesCompleteOnceAndResendTheSameResult() throws Exception {
        var pool = Executors.newFixedThreadPool(4);
        var start = new CyclicBarrier(4);
        try {
            var jobs = new ArrayList<Future<?>>();
            for (int i = 0; i < 4; i++) jobs.add(pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                service.handle(EventEnvelope.from(envelope(event, payload(request, user, user))));
                return null;
            }));
            for (var job : jobs) job.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        awaitResult("DONE");
        assertThat(inbox(event)).isOne();
        String completed = scalar("SELECT completed_at::text FROM preference.privacy_operation WHERE user_id=?");
        eventually(() -> assertThat(unpublished()).isZero());
        int published = results(request).size();

        send();
        eventually(() -> assertThat(results(request)).hasSizeGreaterThan(published));
        assertThat(results(request).stream().map(e -> e.get("eventId")).distinct()).hasSize(1);
        assertThat(db.queryForObject("SELECT count(*) FROM preference.outbox_event WHERE aggregate_id=?",
                Integer.class, request)).isOne();
        assertThat(scalar("SELECT completed_at::text FROM preference.privacy_operation WHERE user_id=?")).isEqualTo(completed);
    }

    // ---- 동시 처리

    @RepeatedTest(8)
    void concurrentResetBehaviorAndRebuildStayConsistent() throws Exception {
        onboard(user, key(), 200);
        String resetKey = key(), wishKey = key();
        var jobs = List.<Callable<Integer>>of(
                () -> { service.handle(EventEnvelope.from(envelope(event, payload(request, user, user)))); return 0; },
                () -> status(reset(resetKey)),
                () -> status(wish(wishKey, "0")),
                () -> {
                    try {
                        activity.rebuild(user, 0);
                        return 200;
                    } catch (IllegalStateException blockedOrReset) {
                        return 409;
                    }
                });
        var pool = Executors.newFixedThreadPool(jobs.size());
        var start = new CyclicBarrier(jobs.size());
        var statuses = new ArrayList<Integer>();
        try {
            var futures = new ArrayList<Future<Integer>>();
            for (var job : jobs) futures.add(pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return job.call();
            }));
            for (var future : futures) statuses.add(future.get(20, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertThat(statuses.get(1)).isIn(200, 403);
        assertThat(statuses.get(2)).isIn(200, 401, 409);
        assertThat(state(request)).isEqualTo("LOCAL_DONE");
        // 응답이 성공한 것만, 성공한 만큼 저장됐고 순번과 참조가 맞는다.
        assertThat(scalar("SELECT preference_epoch FROM preference.user_preference WHERE user_id=?"))
                .isEqualTo(statuses.get(1) == 200 ? "1" : "0");
        assertThat(count("wishlist")).isEqualTo(statuses.get(2) == 200 ? 1 : 0);
        assertThat(resets.consistent(user)).isTrue();
        var settled = rows(user);
        assertThat(status(reset(resetKey))).isEqualTo(403);
        assertThat(status(wish(wishKey, "0"))).isEqualTo(401);
        assertThatThrownBy(() -> activity.rebuild(user, statuses.get(1) == 200 ? 1 : 0))
                .isInstanceOf(IllegalStateException.class);
        assertThat(rows(user)).isEqualTo(settled);
    }

    /** 사용자 행의 잠금 대기 순서를 고정해 스와이프와 탈퇴가 각각 먼저 잠그는 경우를 모두 만든다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void swipeAndWithdrawalAreSerializedInLockOrder(boolean swipeFirst) throws Exception {
        var saved = firstSwipe();
        var racing = swipe(1, 2, "LEFT");
        var before = ledger();
        Callable<Integer> swipe = () -> status(swipeRequest(racing));
        Callable<Integer> withdrawal = this::withdraw;
        var pool = Executors.newFixedThreadPool(2);
        try {
            var futures = new ArrayList<Future<Integer>>();
            tx.executeWithoutResult(held -> {
                db.queryForObject("SELECT user_id FROM preference.user_preference WHERE user_id=? FOR UPDATE", String.class, user);
                futures.add(pool.submit(swipeFirst ? swipe : withdrawal));
                awaitUserLockWaiters(1);
                futures.add(pool.submit(swipeFirst ? withdrawal : swipe));
                awaitUserLockWaiters(2);
            });
            int first = futures.get(0).get(20, TimeUnit.SECONDS), second = futures.get(1).get(20, TimeUnit.SECONDS);
            assertThat(swipeFirst ? first : second).isEqualTo(swipeFirst ? 200 : 401);
        } finally {
            pool.shutdownNow();
        }
        assertSwipeLedger(swipeFirst, before, saved, racing);
    }

    @RepeatedTest(8)
    void simultaneousSwipeAndWithdrawalStayConsistent() throws Exception {
        var saved = firstSwipe();
        var racing = swipe(1, 2, "LEFT");
        var before = ledger();
        var start = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        int status;
        try {
            var swipe = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return status(swipeRequest(racing));
            });
            var withdrawal = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return withdraw();
            });
            withdrawal.get(20, TimeUnit.SECONDS);
            status = swipe.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(status).isIn(200, 401);
        assertSwipeLedger(status == 200, before, saved, racing);
    }

    private int withdraw() {
        service.handle(EventEnvelope.from(envelope(event, payload(request, user, user))));
        return 0;
    }

    private void awaitUserLockWaiters(int expected) {
        // lock_timeout(2초)보다 먼저 확인을 끝내야 한다. 트랜잭션 안의 통계는 고정되므로 매번 비운다.
        await().atMost(Duration.ofMillis(1_500)).pollInterval(Duration.ofMillis(10)).pollInSameThread().until(() -> {
            db.execute("SELECT pg_stat_clear_snapshot()");
            return db.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock'
                       AND query LIKE '%preference.user_preference%FOR UPDATE%' AND pid<>pg_backend_pid()
                    """, Integer.class) == expected;
        });
    }

    /** 첫 스와이프(LIKE)를 저장하고 두 번째 카드를 노출한다. 다음 스와이프가 저장되면 첫 행동이 확정된다. */
    private JsonNode firstSwipe() throws Exception {
        db.update("INSERT INTO preference.user_preference(user_id) VALUES (?)", user);
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                    allergy_selection_status,completed_at) VALUES (?,'v1','[]','[]','NONE',now())
                """, user);
        db.update("""
                INSERT INTO preference.swipe_session(session_id,user_id,generation,scope_key,mode,status,navigation_state)
                VALUES (?,?,0,'ALL','POPULAR','ACTIVE','{"writerId":"w","currentSlotNo":1,"nextSlotNo":2}')
                """, user, user);
        db.update("""
                INSERT INTO preference.recommendation_snapshot(snapshot_id,user_id,session_id,preference_epoch,
                    authority_revision,constraint_version,session_generation,catalog_version,payload)
                VALUES (?,?,?,0,0,0,0,'v1','{}')
                """, user, user, user);
        for (int i = 1; i <= 3; i++) {
            db.update("""
                    INSERT INTO preference.product_snapshot(product_id,name,catalog_version,source_revision,price_krw,source_payload)
                    VALUES (?,'food','v1',1,1200,?::jsonb)
                    """, user + i, """
                    {"recommendationV2":{"catalogVersion":"v1","productVersion":"1","ingredientInfoStatus":"COMPLETE",
                     "productId":"%s","recommendable":true,"saleStatus":"ON_SALE","safetyInfoStatus":"COMPLETE",
                     "safetyMetadataVersion":"v1","allergenIds":[],"ingredientIds":["egg"]}}
                    """.formatted(user + i));
            db.update("""
                    INSERT INTO preference.swipe_slot(slot_no,session_id,product_id,snapshot_id,slot_state,delivery_context)
                    VALUES (?,?,?,?,'FROZEN',?::jsonb)
                    """, i, user, user + i, user, """
                    {"writerId":"w","assignmentGeneration":0,"policyVersion":"5.11","actualType":"POPULAR",
                     "frozenRole":"%s","gateEvidence":"READY","cardToken":"t%d","nextSlotNo":%d,
                     "card":{"name":"food","price":1200,"soldOut":false,"imageUrls":["food.jpg"],"rating":4,"reviewCount":3,
                     "requestedSlotType":"POPULAR","relaxationLevel":0,"slotType":"POPULAR",
                     "ingredients":[{"semanticId":"egg","name":"달걀"}]}}
                    """.formatted(i == 1 ? "CURRENT" : "NEXT", i, i + 1));
        }
        expose(1);
        var command = swipe(0, 1, "RIGHT");
        assertThat(status(swipeRequest(command))).isEqualTo(200);
        assertThat(status(swipeRequest(command))).isEqualTo(200); // 탈퇴 전에는 같은 명령의 응답을 다시 준다
        expose(2);
        return command;
    }

    private void expose(int slot) {
        db.update("""
                UPDATE preference.swipe_slot SET exposed_at=now(),slot_state='EXPOSED',
                    delivery_context=delivery_context||jsonb_build_object('firstExposure',?::jsonb,'countedExposureId',slot_no::text)
                 WHERE session_id=? AND slot_no=?
                """, swipes.exposureEvidence(user + slot, "v1").orElseThrow().toString(), user, slot);
    }

    private JsonNode swipe(int revision, int slot, String direction) {
        return json.createObjectNode().put("commandId", key()).put("sessionId", user).put("scopeGeneration", "0")
                .put("epoch", "0").put("expectedAuthorityRevision", String.valueOf(revision))
                .put("cardToken", "t" + slot).put("productId", user + slot).put("direction", direction);
    }

    private MockHttpServletRequestBuilder swipeRequest(JsonNode command) {
        return body(post("/api/v1/home/swipes"), command);
    }

    private Map<String, String> ledger() {
        var rows = rows(user);
        rows.put("swipe_slot", scalar("SELECT string_agg(s::text,'|' ORDER BY slot_no) FROM preference.swipe_slot s WHERE session_id=?"));
        return rows;
    }

    private void assertSwipeLedger(boolean stored, Map<String, String> before, JsonNode saved, JsonNode racing)
            throws Exception {
        assertThat(state(request)).isEqualTo("LOCAL_DONE");
        assertThat(inbox(event)).isOne();
        var after = ledger();
        if (stored) {
            // 두 번째 스와이프가 첫 LIKE를 확정하고 자신은 대기 행동으로 남는다.
            assertThat(db.queryForList("""
                    SELECT product_id||':'||action_type||':'||status||':'||coalesce(event_ord::text,'-')
                      FROM preference.swipe_action WHERE user_id=? ORDER BY product_id
                    """, String.class, user)).containsExactly(user + "1:LIKE:CONFIRMED:1", user + "2:TASTE_DISLIKE:PENDING:-");
            assertThat(scalar("""
                    SELECT authority_revision||'/'||next_event_ord||'/'||confirmed_like_count
                      FROM preference.user_preference WHERE user_id=?
                    """)).isEqualTo("2/2/1");
            assertThat(count("command_receipt")).isEqualTo(2);
            assertThat(count("general_activity_day")).isOne();
        } else {
            assertThat(after).isEqualTo(before);
        }
        assertThat(resets.consistent(user)).isTrue();

        // 이미 성공한 명령, 경합한 명령, 현재 상태에 맞는 새 명령을 모두 거부하고 아무것도 바꾸지 않는다.
        for (var command : List.of(saved, racing, stored ? swipe(2, 3, "RIGHT") : swipe(1, 2, "RIGHT"))) {
            assertThat(status(swipeRequest(command))).isEqualTo(401);
        }
        assertThat(ledger()).isEqualTo(after);
        assertThat(state(request)).isEqualTo("LOCAL_DONE");
        awaitResult("DONE");
        assertThat(results(request)).hasSize(1);
    }

    @RepeatedTest(5)
    void firstOnboardingRacingWithWithdrawalNeverSavesAfterBlock() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        try {
            var saved = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return status(onboarding(user, key()));
            });
            var withdrawn = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                service.handle(EventEnvelope.from(envelope(event, payload(request, user, user))));
                return null;
            });
            withdrawn.get(20, TimeUnit.SECONDS);
            int status = saved.get(20, TimeUnit.SECONDS);
            assertThat(status).isIn(200, 401);
            assertThat(count("onboarding")).isEqualTo(status == 200 ? 1 : 0);
        } finally {
            pool.shutdownNow();
        }
        assertThat(state(request)).isEqualTo("LOCAL_DONE");
    }

    // ---- 도우미

    private void send() { send(event, request, user); }

    private void send(String eventId, String requestId, String userId) {
        redis.opsForStream().add(EVENTS, envelope(eventId, payload(requestId, userId, userId)));
    }

    /** identity-service WithdrawalService가 남기는 봉투와 payload */
    private Map<String, String> envelope(String eventId, Map<String, Object> payload) {
        return new LinkedHashMap<>(Map.of("eventId", eventId, "eventType", "UserWithdrawn", "aggregateType", "User",
                "aggregateId", String.valueOf(payload.get("userId")), "aggregateRevision", "1", "schemaVersion", "1",
                "occurredAt", "2026-12-28T01:02:03.123456Z", "payload", json.writeValueAsString(payload)));
    }

    private Map<String, Object> payload(String requestId, String userId, String lifecycleKey) {
        return new LinkedHashMap<>(Map.of("requestId", requestId, "userId", userId,
                "withdrawnAt", "2026-12-28T01:02:03.123456Z", "lifecycleKey", lifecycleKey));
    }

    private Map<Object, Object> awaitResult(String status) {
        eventually(() -> assertThat(results(request)).anyMatch(e -> status.equals(resultStatus(e))));
        return results(request).stream().filter(e -> status.equals(resultStatus(e))).findFirst().orElseThrow();
    }

    private String resultStatus(Map<Object, Object> result) {
        return json.readTree((String) result.get("payload")).path("status").asString();
    }

    private List<Map<Object, Object>> results(String requestId) {
        return events(RESULTS).stream().filter(e -> requestId.equals(e.get("aggregateId"))).toList();
    }

    private List<Map<Object, Object>> dead(String eventId) {
        return events(DEAD).stream().filter(e -> eventId.equals(e.get("eventId"))).toList();
    }

    private List<Map<Object, Object>> events(String stream) {
        return redis.opsForStream().range(stream, Range.unbounded()).stream().map(r -> r.getValue()).toList();
    }

    private String state(String requestId) {
        return db.queryForList("SELECT state FROM preference.privacy_operation WHERE withdrawal_request_id=?",
                String.class, requestId).stream().findFirst().orElse(null);
    }

    private int inbox(String eventId) {
        return db.queryForObject("""
                SELECT count(*) FROM preference.inbox_event WHERE event_id=?
                   AND consumer_name='preference-service.EVT-001' AND source_service='identity-service'
                """, Integer.class, eventId);
    }

    private int unpublished() {
        return db.queryForObject("SELECT count(*) FROM preference.outbox_event WHERE aggregate_id=? AND published_at IS NULL",
                Integer.class, request);
    }

    private String scalar(String sql) { return db.queryForObject(sql, String.class, user); }

    private int count(String table) {
        return db.queryForObject("SELECT count(*) FROM preference." + table + " WHERE user_id=?", Integer.class, user);
    }

    private Map<String, String> rows(String id) {
        var rows = new LinkedHashMap<String, String>();
        for (String table : USER_TABLES) rows.put(table, db.queryForObject("SELECT coalesce(string_agg(t::text,'|' "
                + "ORDER BY t::text),'') FROM preference." + table + " t WHERE user_id=?", String.class, id));
        return rows;
    }

    private List<String> shared() {
        return List.of("product_snapshot", "pantry_item", "catalog_replica_state", "attribute_definition_snapshot").stream()
                .map(table -> db.queryForObject("SELECT coalesce(string_agg(t::text,'|' ORDER BY t::text),'') "
                        + "FROM preference." + table + " t", String.class)).toList();
    }

    /** 이 테스트의 요청에 걸리는 행만 정한 SQLSTATE로 실패시킨다. FAILED 결과는 저장되어야 하므로 DONE만 막는다. */
    private AutoCloseable failOn(String table, String action, String sqlState) {
        String name = "fail_" + request.replace("-", "");
        String match = switch (table) {
            case "outbox_event" -> "NEW.aggregate_id='" + request + "' AND NEW.payload->>'status'='DONE'";
            case "inbox_event" -> "NEW.event_id='" + event + "'";
            default -> "NEW.withdrawal_request_id='" + request + "'";
        };
        db.execute("CREATE FUNCTION preference." + name + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF " + match
                + " THEN RAISE EXCEPTION 'injected' USING ERRCODE='" + sqlState + "'; END IF; RETURN NEW; END $$");
        db.execute("CREATE TRIGGER " + name + " BEFORE " + action + " ON preference." + table
                + " FOR EACH ROW EXECUTE FUNCTION preference." + name + "()");
        return () -> db.execute("DROP FUNCTION preference." + name + "() CASCADE");
    }

    private int status(MockHttpServletRequestBuilder builder) throws Exception {
        return mvc.perform(builder.with(r -> {
            if (r.getHeader("X-User-Id") == null && r.getHeader("X-Internal-Key") == null) r.addHeader("X-User-Id", user);
            return r;
        })).andReturn().getResponse().getStatus();
    }

    private MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder builder, JsonNode body) {
        return builder.contentType(MediaType.APPLICATION_JSON).content(body.toString());
    }

    private MockHttpServletRequestBuilder onboarding(String id, String key) {
        return put("/api/v1/onboarding").header("X-User-Id", id).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(ONBOARDING);
    }

    private void onboard(String id, String key, int expected) throws Exception {
        assertThat(status(onboarding(id, key))).isEqualTo(expected);
    }

    private MockHttpServletRequestBuilder wish(String key, String epoch) {
        return put("/api/v1/wishes/" + user).header("Preference-Epoch", epoch).header("Idempotency-Key", key);
    }

    private MockHttpServletRequestBuilder seasoning(String key) {
        var body = json.createObjectNode();
        body.putArray("pantryItemIds");
        body.putArray("customNames").add("소금");
        return body(put("/api/v1/preferences/me/seasonings").header("If-Match", "\"0\"").header("Idempotency-Key", key), body);
    }

    private MockHttpServletRequestBuilder patch(String key) {
        return body(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/v1/preferences/me")
                .header("If-Preference-Profile-Version", "1").header("Idempotency-Key", key),
                json.createObjectNode().put("householdSize", "ONE"));
    }

    private MockHttpServletRequestBuilder reset(String key) {
        return body(post("/api/v1/preferences/me/reset"),
                json.createObjectNode().put("commandId", key).put("expectedEpoch", "0"));
    }

    private static void eventually(ThrowingRunnable assertion) {
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(50)).ignoreExceptions()
                .untilAsserted(assertion);
    }
}
