package com.yorijori.preference;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "preference.home.approved-dictionary=d1",
        "preference.home.approved-safety-metadata=safety-01",
        "INTERNAL_API_KEY=test-only", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.datasource.password=test-only", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false",
        "preference.onboarding.ingredients[0].semantic-id=TEST-CUCUMBER",
        "preference.onboarding.ingredients[0].name=오이",
        "preference.onboarding.ingredient-release-version=ingredient-1111111111111111111111111111111111111111111111111111111111111111"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class ProfilePostgresTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private static final String BODY = """
            {"shoppingType":"FAMILY","shoppingSituations":["KIDS_LUNCH","SOLO"],
             "householdSize":"THREE_FOUR","cookingFrequency":"WEEKLY_3_5",
             "favoriteFoodIds":["KOREAN","BUNSIK"],"cannotEatSemanticIds":["TEST-CUCUMBER"],
             "allergy":{"none":false,"allergenCodes":["MILK","MILK"],"customAllergens":["  들깨  ","들깨"]}}
            """;
    private final String user = UUID.randomUUID().toString();
    private final String key = UUID.randomUUID().toString();

    private MockHttpServletRequestBuilder submit(String id, String body) {
        return put("/api/v1/onboarding").header("X-User-Id", user).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", id).content(body);
    }

    private int count(String table) {
        String column = table.equals("outbox_event") ? "aggregate_id" : "user_id";
        return jdbc.queryForObject("SELECT count(*) FROM preference." + table + " WHERE " + column + " = ?",
                Integer.class, user);
    }

    private static final String ME = "/api/v1/preferences/me";
    private static final String VERSION = "Preference-Profile-Version";
    private static final String NONE = """
            {"allergy":{"none":true,"allergenCodes":[],"customAllergens":[]}}
            """;

    private MockHttpServletRequestBuilder change(String command, String body) {
        return patch(ME).header("X-User-Id", user).header("Idempotency-Key", command)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MockHttpServletRequestBuilder edit(String command, int version, String body) {
        return change(command, body).header("If-" + VERSION, version);
    }

    private MockHttpServletRequestBuilder search() {
        return get("/internal/v1/users/{id}/allergens", user).header("X-Internal-Key", "test-only");
    }

    private void onboard() throws Exception {
        mvc.perform(submit(key, BODY)).andExpect(status().isOk());
    }

    @Test
    void requiresMemberAndInternalCredentialsAndKnownProfile() throws Exception {
        mvc.perform(get(ME)).andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/v1/users/{id}/allergens", user).header("X-User-Id", user))
                .andExpect(status().isUnauthorized());
        mvc.perform(search()).andExpect(status().isServiceUnavailable());
        jdbc.update("INSERT INTO preference.user_preference(user_id) VALUES (?)", user);
        mvc.perform(search()).andExpect(status().isServiceUnavailable());
    }

    @Test
    void versionedRetryReturnsLatestProfileWithoutAnotherWrite() throws Exception {
        onboard();
        mvc.perform(get(ME).header("X-User-Id", user)).andExpect(header().string(VERSION, "1"))
                .andExpect(header().string("Preference-Epoch", "0"))
                .andExpect(jsonPath("$.data.customAllergenEntries[0].rawInput").value("  들깨  "))
                .andExpect(jsonPath("$.data.readOnly.shoppingType").value("FAMILY"));
        mvc.perform(search()).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SAFETY_CONTEXT_NOT_READY"));
        String id = UUID.randomUUID().toString();
        mvc.perform(change(id, NONE)).andExpect(status().is(428));
        mvc.perform(edit(id, 0, NONE)).andExpect(status().isConflict());
        mvc.perform(edit(id, 1, NONE)).andExpect(status().isOk()).andExpect(header().string(VERSION, "2"));
        mvc.perform(edit(id, 2, NONE)).andExpect(status().is(422));
        mvc.perform(edit(UUID.randomUUID().toString(), 2, NONE)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("NO_CHANGES"));
        mvc.perform(edit(UUID.randomUUID().toString(), 2, "{\"householdSize\":\"ONE\"}"))
                .andExpect(status().isOk());
        mvc.perform(edit(id, 1, NONE)).andExpect(header().string(VERSION, "3"))
                .andExpect(jsonPath("$.data.householdSize").value("ONE"));
        mvc.perform(search()).andExpect(status().isOk()).andExpect(jsonPath("$.data.allergenCodes").isEmpty())
                .andExpect(jsonPath("$.data.constraintVersion").value("2"))
                .andExpect(jsonPath("$.data.customAllergens").isEmpty())
                .andExpect(jsonPath("$.data.cannotEatEntries").doesNotExist());
        assertThat(count("outbox_event")).isEqualTo(2);
        assertThat(count("command_receipt")).isEqualTo(3);
    }

    @Test
    void rejectsReadOnlyNullAndMalformedFields() throws Exception {
        onboard();
        for (String body : List.of("{\"shoppingType\":\"SINGLE\"}", "{\"householdSize\":null}",
                "{\"householdSize\":\"ONE\",\"householdSize\":\"TWO\"}", "{\"allergy\":{}}",
                "{\"cookingFrequency\":123}", "{\"cannotEatSemanticIds\":[\"unknown\"]}")) {
            mvc.perform(edit(UUID.randomUUID().toString(), 1, body)).andExpect(status().isBadRequest());
        }
        assertThat(count("command_receipt")).isOne();
    }

    @Test
    void clearingDirectDoesNotClearSwipeOrAdvanceEffectiveVersion() throws Exception {
        onboard();
        jdbc.update("""
                INSERT INTO preference.user_constraint
                    (constraint_id,user_id,source_type,target_type,target_id,display_name,status,preference_epoch)
                VALUES (?,?,'SWIPE','INGREDIENT','TEST-CUCUMBER','오이','ACTIVE',0)
                """, UUID.randomUUID().toString(), user);
        mvc.perform(edit(UUID.randomUUID().toString(), 1, "{\"cannotEatSemanticIds\":[]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.cannotEatIngredients").isEmpty())
                .andExpect(jsonPath("$.data.cannotEatEntries[0].sources[0]").value("SWIPE"));
        assertThat(count("outbox_event")).isOne();
    }

    private void cards(String owner) {
        jdbc.update("""
                INSERT INTO preference.swipe_session(session_id,user_id,generation,scope_key,mode,status)
                VALUES (?,?,0,'ALL','POPULAR','ACTIVE')
                """, owner, owner);
        jdbc.update("""
                INSERT INTO preference.recommendation_snapshot
                (snapshot_id,user_id,session_id,preference_epoch,authority_revision,constraint_version,
                 session_generation,catalog_version,payload) VALUES (?,?,?,0,1,1,0,'c1','{}')
                """, owner, owner, owner);
        jdbc.update("""
                INSERT INTO preference.swipe_slot(slot_no,session_id,product_id,snapshot_id,slot_state,exposed_at)
                SELECT i, ?, 'p'||i, ?, 'FROZEN', CASE WHEN i=4 THEN now() END FROM generate_series(1,4) i
                """, owner, owner);
    }

    @Test
    void invalidatesOnlyUnsafeOrUnverifiedPreparedCards() throws Exception {
        onboard();
        cards(user);
        String other = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO preference.user_preference(user_id) VALUES (?)", other);
        cards(other);
        jdbc.update("""
                INSERT INTO preference.catalog_replica_state(catalog_version,dictionary_version,manifest_hash,
                    ingredient_release_version) VALUES ('c1','d1',repeat('a',64),'ingredient-'||repeat('1',64))
                """);
        jdbc.update("""
                INSERT INTO preference.product_snapshot(product_id,name,catalog_version,source_revision,source_payload)
                SELECT 'p'||i,'상품','c1',1,jsonb_build_object('recommendationV2',jsonb_build_object(
                    'catalogVersion','c1','productVersion','1','ingredientInfoStatus','COMPLETE',
                    'safetyInfoStatus','COMPLETE','safetyMetadataVersion','safety-01',
                    'productId','p'||i,'recommendable',true,'saleStatus','ON_SALE',
                    'ingredientIds','[]'::jsonb,'allergenIds',CASE WHEN i=1 THEN '["EGG"]'::jsonb ELSE '[]'::jsonb END))
                FROM generate_series(1,2) i
                """);
        mvc.perform(edit(UUID.randomUUID().toString(), 1, """
                {"allergy":{"none":false,"allergenCodes":["EGG"],"customAllergens":[]}}
                """)).andExpect(status().isOk());
        mvc.perform(search()).andExpect(jsonPath("$.data.allergenCodes[0]").value("EGG"));
        assertThat(jdbc.queryForList("SELECT slot_state FROM preference.swipe_slot WHERE session_id=? ORDER BY slot_no",
                String.class, user)).containsExactly("INVALIDATED", "FROZEN", "INVALIDATED", "FROZEN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM preference.swipe_slot WHERE session_id=? AND slot_state='FROZEN'",
                Integer.class, other)).isEqualTo(4);
    }

    @Test
    void concurrentEditsHaveOneWinner() throws Exception {
        onboard();
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> save = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return mvc.perform(edit(UUID.randomUUID().toString(), 1, NONE)).andReturn().getResponse().getStatus();
            };
            var a = pool.submit(save);
            var b = pool.submit(save);
            assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void outboxFailureRollsBackProfileReceiptAndCards() throws Exception {
        onboard();
        cards(user);
        jdbc.execute("ALTER TABLE preference.outbox_event ADD CONSTRAINT fail_patch CHECK (aggregate_id <> '"
                + user + "') NOT VALID");
        try {
            mvc.perform(edit(UUID.randomUUID().toString(), 1, NONE)).andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.error.code").value("SAVE_FAILED"));
            mvc.perform(get(ME).header("X-User-Id", user)).andExpect(header().string(VERSION, "1"))
                    .andExpect(jsonPath("$.data.customAllergenEntries.length()").value(1));
            assertThat(count("command_receipt")).isOne();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM preference.swipe_slot WHERE session_id=? AND slot_state='FROZEN'",
                    Integer.class, user)).isEqualTo(4);
        } finally {
            jdbc.execute("ALTER TABLE preference.outbox_event DROP CONSTRAINT fail_patch");
        }
    }
}
