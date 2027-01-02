package com.yorijori.preference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {
        "INTERNAL_API_KEY=test-only", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.datasource.password=test-only", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false", "preference.home.approved-dictionary=d1"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class HouseholdSizePostgresTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");

    private static final String API = "/internal/v1/users/{user}/household-size";
    private static final String VERSION = "Preference-Profile-Version";
    private static final String DEFAULT = "{\"useOnboardingDefault\":true}";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @Autowired TransactionTemplate tx;
    private final String user = key();

    private record Reply(int status, String version, JsonNode body) {
        String code() { return body.at("/error/code").asString(); }
        int size() { return body.at("/data/householdSize").intValue(); }
    }

    private static String key() { return UUID.randomUUID().toString(); }

    private static String head(int count) { return "{\"headcount\":" + count + "}"; }

    @BeforeEach
    void setup() {
        db.update("INSERT INTO preference.user_preference(user_id,authority_revision,constraint_version) VALUES (?,30,4)", user);
        db.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,usage_contexts,favorite_food_ids,
                       allergy_selection_status,completed_at,revision,household_size_band,cooking_frequency)
                VALUES (?,'v1','["SOLO"]','[]','NONE',now(),7,'THREE_FOUR','WEEKLY_3_5')
                """, user);
        db.update("""
                INSERT INTO preference.catalog_replica_state(catalog_version,dictionary_version,manifest_hash)
                VALUES ('v1','d1','hash') ON CONFLICT DO NOTHING
                """);
    }

    private MockHttpServletRequestBuilder base(String target, String body) {
        return patch(API, target).header("X-Internal-Key", "test-only")
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MockHttpServletRequestBuilder command(String id, Object version, String body) {
        return base(user, body).header("Idempotency-Key", id).header("If-" + VERSION, version);
    }

    private Reply send(MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
        var reply = new Reply(response.getStatus(), response.getHeader(VERSION), json.readTree(response.getContentAsByteArray()));
        assertThat(reply.body().path("success").asBoolean()).isEqualTo(reply.status() == 200);
        if (reply.status() == 200) assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        else assertThat(reply.version()).isNull();
        return reply;
    }

    private void applied(Reply reply, int size, String version) {
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.size()).isEqualTo(size);
        assertThat(reply.version()).isEqualTo(version);
    }

    private void rejected(MockHttpServletRequestBuilder request, int status, String code) throws Exception {
        var reply = send(request);
        assertThat(reply.status()).isEqualTo(status);
        assertThat(reply.code()).isEqualTo(code);
    }

    /** 조합서비스가 읽는 PREF-I01의 인원과 판. */
    private void context(int size, String version) throws Exception {
        var response = mvc.perform(get("/internal/v1/preferences/users/{user}/combination-context", user)
                .header("X-Internal-Key", "test-only")).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader(VERSION)).isEqualTo(version);
        assertThat(json.readTree(response.getContentAsByteArray()).at("/onboarding/answers/householdSize").intValue())
                .isEqualTo(size);
    }

    private Map<String, Object> stored() {
        return db.queryForMap("SELECT household_size,household_size_band,revision FROM preference.onboarding WHERE user_id=?", user);
    }

    private int receipts() {
        return db.queryForObject("SELECT count(*) FROM preference.command_receipt WHERE user_id=?", Integer.class, user);
    }

    private void unchanged() {
        assertThat(stored()).containsEntry("household_size", null).containsEntry("revision", 7L);
        assertThat(receipts()).isZero();
    }

    private int editProfile(int version, String body) throws Exception {
        return mvc.perform(patch("/api/v1/preferences/me").header("X-User-Id", user).header("Idempotency-Key", key())
                .header("If-" + VERSION, version).contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void savesThenReturnsToOnboardingDefault() throws Exception {
        context(3, "7");
        applied(send(command(key(), 7, head(7))), 7, "8");
        assertThat(stored()).containsEntry("household_size", 7).containsEntry("household_size_band", "THREE_FOUR");
        context(7, "8");
        applied(send(command(key(), 8, DEFAULT)), 3, "9");
        assertThat(stored()).containsEntry("household_size", null).containsEntry("household_size_band", "THREE_FOUR");
        context(3, "9");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 20})
    void acceptsBoundaries(int count) throws Exception {
        applied(send(command(key(), 7, head(count))), count, "8");
        context(count, "8");
    }

    @ParameterizedTest
    @CsvSource({"ONE,1", "TWO,2", "THREE_FOUR,3", "FIVE_PLUS,5"})
    void defaultMatchesCombinationContext(String band, int size) throws Exception {
        db.update("UPDATE preference.onboarding SET household_size_band=?,household_size=9 WHERE user_id=?", band, user);
        applied(send(command(key(), 7, DEFAULT)), size, "8");
        context(size, "8");
    }

    @Test
    void repeatedValueSucceedsWithoutNewVersion() throws Exception {
        applied(send(command(key(), 7, DEFAULT)), 3, "7");
        applied(send(command(key(), 7, head(6))), 6, "8");
        applied(send(command(key(), 8, head(6))), 6, "8");
        assertThat(stored()).containsEntry("household_size", 6).containsEntry("revision", 8L);
        assertThat(receipts()).isEqualTo(3);
    }

    @Test
    void bandAndSavedSizeStayIndependent() throws Exception {
        applied(send(command(key(), 7, head(7))), 7, "8");
        assertThat(editProfile(8, "{\"householdSize\":\"ONE\"}")).isEqualTo(200);
        context(7, "9");
        applied(send(command(key(), 9, DEFAULT)), 1, "10");
        context(1, "10");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "[]", "null", "{}", "{\"headcount\":0}", "{\"headcount\":21}", "{\"headcount\":-1}",
            "{\"headcount\":null}", "{\"headcount\":\"3\"}", "{\"headcount\":3.0}", "{\"headcount\":true}",
            "{\"headcount\":4294967299}", "{\"headcount\":3,\"headcount\":4}", "{\"headcount\":3} {}",
            "{\"useOnboardingDefault\":false}", "{\"useOnboardingDefault\":null}", "{\"useOnboardingDefault\":\"true\"}",
            "{\"useOnboardingDefault\":1}", "{\"headcount\":3,\"useOnboardingDefault\":true}",
            "{\"headcount\":3,\"useOnboardingDefault\":false}", "{\"headcount\":null,\"useOnboardingDefault\":true}",
            "{\"headcount\":3,\"extra\":1}", "{\"householdSize\":3}"})
    void rejectsInvalidBody(String body) throws Exception {
        rejected(command(key(), 7, body), 400, "VALIDATION_ERROR");
        unchanged();
    }

    @Test
    void validatesHeaders() throws Exception {
        rejected(base(user, head(3)).header("Idempotency-Key", key()), 428, "PRECONDITION_REQUIRED");
        for (String version : List.of("", "07", "+7", "-1", "7.0", "\"7\"", "9223372036854775808")) {
            rejected(command(key(), version, head(3)), 400, "VALIDATION_ERROR");
        }
        rejected(command(key(), 7, head(3)).header("If-" + VERSION, "7"), 400, "VALIDATION_ERROR");
        rejected(base(user, head(3)).header("If-" + VERSION, 7), 400, "VALIDATION_ERROR");
        rejected(command("1-1-1-1-1", 7, head(3)), 400, "VALIDATION_ERROR");
        rejected(command(key(), 7, head(3)).header("Idempotency-Key", key()), 400, "VALIDATION_ERROR");
        unchanged();
    }

    @Test
    void validatesCallerAndTarget() throws Exception {
        rejected(patch(API, user).contentType(MediaType.APPLICATION_JSON).content(head(3)), 401, "UNAUTHORIZED");
        rejected(patch(API, user).header("X-Internal-Key", "wrong").contentType(MediaType.APPLICATION_JSON)
                .content(head(3)), 401, "UNAUTHORIZED");
        rejected(command(key(), 7, head(3)).header("X-User-Id", "other"), 403, "FORBIDDEN");
        rejected(base("a".repeat(65), head(3)), 400, "VALIDATION_ERROR");
        unchanged();
        applied(send(command(key(), 7, head(3)).header("X-User-Id", user)), 3, "8");
    }

    @Test
    void unknownAndIncompleteAccounts() throws Exception {
        String unknown = key();
        rejected(base(unknown, head(3)).header("Idempotency-Key", key()).header("If-" + VERSION, 0), 404, "USER_NOT_FOUND");
        assertThat(db.queryForObject("SELECT count(*) FROM preference.user_preference WHERE user_id=?",
                Integer.class, unknown)).isZero();
        db.update("UPDATE preference.onboarding SET completed_at=NULL WHERE user_id=?", user);
        rejected(command(key(), 7, head(3)), 409, "ONBOARDING_INCOMPLETE");
        db.update("UPDATE preference.onboarding SET completed_at=now(),household_size_band=NULL WHERE user_id=?", user);
        rejected(command(key(), 7, DEFAULT), 409, "ONBOARDING_INCOMPLETE");
        unchanged();
    }

    @Test
    void replayReturnsFirstResultBeforeVersionCheck() throws Exception {
        String save = key();
        String release = key();
        applied(send(command(save, 7, head(7))), 7, "8");
        applied(send(command(release, 8, DEFAULT)), 3, "9");
        assertThat(editProfile(9, "{\"householdSize\":\"FIVE_PLUS\"}")).isEqualTo(200);
        applied(send(command(save, 7, head(7))), 7, "8");
        applied(send(command(save.toUpperCase(java.util.Locale.ROOT), 7, "{ \"headcount\" : 7 }")), 7, "8");
        applied(send(command(release, 8, DEFAULT)), 3, "9");
        rejected(command(save, 7, head(6)), 422, "COMMAND_PAYLOAD_MISMATCH");
        rejected(command(save, 7, DEFAULT), 422, "COMMAND_PAYLOAD_MISMATCH");
        rejected(command(save, 10, head(7)), 422, "COMMAND_PAYLOAD_MISMATCH");
        rejected(command(key(), 7, head(7)), 409, "VERSION_CONFLICT");
        context(5, "10");
    }

    @Test
    void keyUsedByAnotherCommandIsRejected() throws Exception {
        String id = key();
        db.update("""
                INSERT INTO preference.command_receipt(command_id,user_id,request_hash,preference_epoch,response_payload)
                VALUES (?,?,repeat('0',64),0,'{"operation":"PREF-005"}')
                """, id, user);
        rejected(command(id, 7, head(3)), 422, "COMMAND_PAYLOAD_MISMATCH");
        assertThat(stored()).containsEntry("household_size", null);
    }

    @Test
    void leavesSafetyAndRecommendationStateAlone() throws Exception {
        String sql = "SELECT * FROM preference.user_preference WHERE user_id=?";
        var before = db.queryForMap(sql, user);
        applied(send(command(key(), 7, head(7))), 7, "8");
        applied(send(command(key(), 8, DEFAULT)), 3, "9");
        assertThat(db.queryForMap(sql, user)).isEqualTo(before);
        assertThat(db.queryForObject("SELECT count(*) FROM preference.outbox_event WHERE aggregate_id=?",
                Integer.class, user)).isZero();
    }

    @Test
    void resetKeepsSizeAndCommandResult() throws Exception {
        String id = key();
        applied(send(command(id, 7, head(7))), 7, "8");
        int reset = mvc.perform(post("/api/v1/preferences/me/reset").header("X-User-Id", user)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"commandId\":\"" + key() + "\",\"expectedEpoch\":\"0\"}")).andReturn().getResponse().getStatus();
        assertThat(reset).isEqualTo(200);
        context(7, "8");
        applied(send(command(id, 7, head(7))), 7, "8");
        applied(send(command(key(), 8, DEFAULT)), 3, "9");
    }

    @Test
    void withdrawnUserIsBlockedEvenOnReplay() throws Exception {
        String id = key();
        applied(send(command(id, 7, head(7))), 7, "8");
        db.update("INSERT INTO preference.privacy_operation VALUES (?,?,'life','BLOCKED',now(),null)", key(), user);
        rejected(command(id, 7, head(7)), 404, "USER_NOT_FOUND");
        rejected(command(key(), 8, DEFAULT), 404, "USER_NOT_FOUND");
        assertThat(stored()).containsEntry("household_size", 7).containsEntry("revision", 8L);
    }

    private <T> List<T> together(Callable<T> first, Callable<T> second) throws Exception {
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return first.call(); });
            var b = pool.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return second.call(); });
            return List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentCommands() throws Exception {
        String id = key();
        for (var reply : together(() -> send(command(id, 7, head(7))), () -> send(command(id, 7, head(7))))) {
            applied(reply, 7, "8");
        }
        assertThat(receipts()).isOne();
        var results = together(() -> send(command(key(), 8, head(4))), () -> send(command(key(), 8, head(5))));
        assertThat(results).extracting(Reply::status).containsExactlyInAnyOrder(200, 409);
        int winner = results.stream().filter(r -> r.status() == 200).findFirst().orElseThrow().size();
        context(winner, "9");
    }

    @Test
    void concurrentProfileEditIsNotLost() throws Exception {
        var statuses = together(() -> send(command(key(), 7, head(9))).status(),
                () -> editProfile(7, "{\"householdSize\":\"ONE\"}"));
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        // 진 쪽이 새 판으로 다시 보내면 두 변경이 모두 남는다.
        if (statuses.get(0) == 409) applied(send(command(key(), 8, head(9))), 9, "9");
        else assertThat(editProfile(8, "{\"householdSize\":\"ONE\"}")).isEqualTo(200);
        assertThat(stored()).containsEntry("household_size", 9).containsEntry("household_size_band", "ONE")
                .containsEntry("revision", 9L);
    }

    @Test
    void lockTimeoutIsRetryableWithSameCommand() throws Exception {
        String id = key();
        tx.executeWithoutResult(status -> {
            db.queryForList("SELECT user_id FROM preference.user_preference WHERE user_id=? FOR UPDATE", user);
            var reply = CompletableFuture.supplyAsync(() -> {
                try {
                    return send(command(id, 7, head(7)));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }).orTimeout(15, TimeUnit.SECONDS).join();
            assertThat(reply.status()).isEqualTo(503);
            assertThat(reply.code()).isEqualTo("SAVE_RESULT_UNKNOWN");
        });
        unchanged();
        applied(send(command(id, 7, head(7))), 7, "8");
    }

    @Test
    void receiptFailureRollsBackSize() throws Exception {
        db.execute("ALTER TABLE preference.command_receipt ADD CONSTRAINT fail_size CHECK (user_id<>'" + user + "') NOT VALID");
        try {
            rejected(command(key(), 7, head(7)), 500, "SAVE_FAILED");
            unchanged();
        } finally {
            db.execute("ALTER TABLE preference.command_receipt DROP CONSTRAINT fail_size");
        }
    }
}
