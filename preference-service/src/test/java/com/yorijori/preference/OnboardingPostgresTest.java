package com.yorijori.preference;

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
import javax.sql.DataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "INTERNAL_API_KEY=test-only", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.datasource.password=test-only", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false",
        "preference.onboarding.ingredients[0].semantic-id=TEST-CUCUMBER",
        "preference.onboarding.ingredients[0].name=오이"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class OnboardingPostgresTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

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

    private MockHttpServletRequestBuilder lookup() {
        return get("/internal/v1/users/{id}/onboarding-status", user)
                .header("X-Internal-Key", "test-only");
    }

    private int count(String table) {
        String column = table.equals("outbox_event") ? "aggregate_id" : "user_id";
        return jdbc.queryForObject("SELECT count(*) FROM preference." + table + " WHERE " + column + " = ?",
                Integer.class, user);
    }

    @Test
    void optionsAndSearchFollowScreenOrder() throws Exception {
        mvc.perform(get("/api/v1/onboarding/options").header("X-User-Id", user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shoppingTypes.length()").value(5))
                .andExpect(jsonPath("$.data.shoppingSituations.length()").value(7))
                .andExpect(jsonPath("$.data.cannotEatIngredients[0].semanticId").value("TEST-CUCUMBER"))
                .andExpect(jsonPath("$.data.householdSizes.length()").value(4))
                .andExpect(jsonPath("$.data.cookingFrequencies.length()").value(4))
                .andExpect(jsonPath("$.data.foodCards.length()").value(6))
                .andExpect(jsonPath("$.data.foodCards[0].foodId").value("KOREAN"))
                .andExpect(jsonPath("$.data.foodCards[0].name").value("한식"))
                .andExpect(jsonPath("$.data.foodCards[*].imageUrl").doesNotHaveJsonPath());
        mvc.perform(get("/api/v1/allergens").header("X-User-Id", user))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalCount").value(22))
                .andExpect(jsonPath("$.data.items[8].isMajor").value(true))
                .andExpect(jsonPath("$.data.items[9].isMajor").value(false));
        mvc.perform(get("/api/v1/allergens").principal(() -> user).param("keyword", "깨"))
                .andExpect(jsonPath("$.data.items[0].allergenCode").value("SESAME"));
        mvc.perform(get("/api/v1/allergens").principal(() -> user).param("keyword", "들깨"))
                .andExpect(jsonPath("$.data.totalCount").value(0)).andExpect(jsonPath("$.data.items").isEmpty());
    }

    @Test
    void missingOrAmbiguousIdentityAndInvalidInternalKeyAreRejected() throws Exception {
        mvc.perform(get("/api/v1/onboarding/options").header("X-User-Id", user, "other")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/allergens")).andExpect(status().isUnauthorized());
        mvc.perform(put("/api/v1/onboarding").header("X-User-Id", " ").header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/v1/users/{id}/onboarding-status", user).principal(() -> user))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/v1/users/{id}/onboarding-status", user).header("X-Internal-Key", "wrong"))
                .andExpect(status().isUnauthorized());
        assertThat(count("user_preference")).isZero();
    }

    @Test
    void newIdentityAccountIsIncompleteWithoutCreatingPreferenceRows() throws Exception {
        mvc.perform(lookup()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.onboardingCompleted").value(false))
                .andExpect(jsonPath("$.data.completedAt").value(org.hamcrest.Matchers.nullValue()));
        assertThat(count("user_preference")).isZero();
        assertThat(count("onboarding")).isZero();
    }

    @Test
    @Transactional
    void databaseFailureIsNotReportedAsIncomplete() throws Exception {
        // 이 테스트 트랜잭션에서만 조회를 실패시키고 종료 시 테이블명을 복원한다.
        jdbc.execute("ALTER TABLE preference.onboarding RENAME TO onboarding_unavailable");
        mvc.perform(lookup()).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("PROFILE_READ_UNAVAILABLE"))
                .andExpect(jsonPath("$.data.onboardingCompleted").doesNotExist());
    }

    @Test
    void commitsOnceAndReplaysBeforeCheckingChangedInput() throws Exception {
        mvc.perform(submit(key, BODY)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.onboardingCompleted").value(true));
        mvc.perform(lookup()).andExpect(status().isOk()).andExpect(jsonPath("$.data.onboardingCompleted").value(true))
                .andExpect(jsonPath("$.data.completedAt").isNotEmpty());
        String reordered = BODY.replace("\"none\":false,", "").replace("\"customAllergens\"", "\"none\":false,\"customAllergens\"");
        mvc.perform(submit(key, reordered)).andExpect(status().isOk());
        mvc.perform(submit(key, BODY.replace("  들깨  ", "들깨"))).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("COMMAND_PAYLOAD_MISMATCH"));
        mvc.perform(submit(key, BODY.replace("KIDS_LUNCH", "UNKNOWN"))).andExpect(status().isUnprocessableContent());
        mvc.perform(submit(UUID.randomUUID().toString(), BODY)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_ONBOARDED"));
        assertThat(count("user_constraint")).isEqualTo(3);
        assertThat(count("command_receipt")).isOne();
        assertThat(count("outbox_event")).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT questionnaire_version = 'v1' AND revision = 1 AND household_size IS NULL
                    AND household_size_band = 'THREE_FOUR' AND allergy_selection_status = 'SELECTED'
                    AND favorite_food_ids = '["KOREAN","BUNSIK"]'::jsonb AND usage_contexts = '["KIDS_LUNCH","SOLO"]'::jsonb
                FROM preference.onboarding WHERE user_id = ?
                """, Boolean.class, user)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT raw_input_text FROM preference.user_constraint
                WHERE user_id = ? AND mapping_status = 'UNMAPPED' AND target_id IS NULL
                """, String.class, user)).isEqualTo("  들깨  ");
        assertThat(jdbc.queryForObject("""
                SELECT event_type = 'EVT-003' AND payload->'allergenCodes' = '["MILK"]'::jsonb
                    AND payload->'cannotEatSemanticIds' = '["TEST-CUCUMBER"]'::jsonb AND payload::text NOT LIKE '%들깨%'
                FROM preference.outbox_event WHERE aggregate_id = ?
                """, Boolean.class, user)).isTrue();
        assertThat(jdbc.queryForObject("SELECT response_payload::text FROM preference.command_receipt WHERE user_id=?",
                String.class, user)).doesNotContain("들깨");
    }

    @Test
    void noneAndNoIngredientsAreAllowed() throws Exception {
        String empty = """
                {"shoppingType":"FAMILY","shoppingSituations":["SOLO"],"householdSize":"ONE",
                 "cookingFrequency":"DAILY","favoriteFoodIds":["KOREAN"],
                 "allergy":{"none":true,"allergenCodes":[],"customAllergens":[]}}
                """;
        mvc.perform(submit(key, empty)).andExpect(status().isOk());
        assertThat(count("user_constraint")).isZero();
        assertThat(jdbc.queryForObject("SELECT allergy_selection_status FROM preference.onboarding WHERE user_id=?",
                String.class, user)).isEqualTo("NONE");
        assertThat(count("outbox_event")).isOne();
    }

    @Test
    void validatesInputBeforeCommittingAnyRows() throws Exception {
        mvc.perform(put("/api/v1/onboarding").principal(() -> user).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isBadRequest());
        mvc.perform(submit("1-1-1-1-1", BODY)).andExpect(status().isBadRequest());
        for (String invalid : List.of(BODY.replace("false", "true"), BODY.replace("false", "\"false\""),
                BODY.replace("\"favoriteFoodIds\":[\"KOREAN\",\"BUNSIK\"],", ""),
                BODY.replace("KOREAN", "UNKNOWN"),
                BODY.replace("\"KOREAN\",\"BUNSIK\"", ""), BODY.replace("\"KIDS_LUNCH\",\"SOLO\"", ""),
                BODY.replace("WEEKLY_3_5", "sometimes"), BODY.replace("THREE_FOUR", "4"),
                BODY.replace("MILK", "UNKNOWN"), BODY.replace("TEST-CUCUMBER", "3855"),
                BODY.replace("들깨", " "), BODY.replace("들깨", "들깨\\n"), BODY.replace("들깨", "가".repeat(256)),
                BODY.replace("\"들깨\"", "3"), BODY.replace("\"FAMILY\"", "null"), BODY.replace("\"FAMILY\"", "\"X\""))) {
            mvc.perform(submit(key, invalid)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        }
        assertThat(count("user_preference")).isZero();
    }

    @Test
    void blockedAccountCannotRecreateProfile() throws Exception {
        jdbc.update("""
                INSERT INTO preference.privacy_operation (withdrawal_request_id,user_id,source_lifecycle_key,state)
                VALUES (?,?,'first','BLOCKED')
                """, key, user);
        mvc.perform(submit(key, BODY)).andExpect(status().isUnauthorized());
        mvc.perform(lookup()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("USER_NOT_FOUND"));
        assertThat(count("user_preference")).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentSubmissionsHaveOneEffect(boolean sameKey) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        try {
            Callable<Integer> attempt = () -> {
                start.await(5, TimeUnit.SECONDS);
                return mvc.perform(submit(sameKey ? key : UUID.randomUUID().toString(), BODY))
                        .andReturn().getResponse().getStatus();
            };
            var a = pool.submit(attempt);
            var b = pool.submit(attempt);
            assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, sameKey ? 200 : 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("onboarding")).isOne();
        assertThat(count("command_receipt")).isOne();
        assertThat(count("outbox_event")).isOne();
        assertThat(jdbc.queryForObject("SELECT constraint_version FROM preference.user_preference WHERE user_id=?",
                Long.class, user)).isOne();
    }

    @Test
    void lockTimeoutCanBeRetriedWithSameKey() throws Exception {
        jdbc.update("INSERT INTO preference.user_preference(user_id) VALUES (?)", user);
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (var stmt = connection.prepareStatement(
                    "SELECT user_id FROM preference.user_preference WHERE user_id=? FOR UPDATE")) {
                stmt.setString(1, user);
                try (var rows = stmt.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    mvc.perform(submit(key, BODY)).andExpect(status().isServiceUnavailable())
                            .andExpect(jsonPath("$.error.code").value("SAVE_RESULT_UNKNOWN"));
                }
            } finally {
                connection.rollback();
            }
        }
        assertThat(count("command_receipt")).isZero();
        mvc.perform(submit(key, BODY)).andExpect(status().isOk());
        assertThat(count("command_receipt")).isOne();
    }

    @Test
    void outboxFailureRollsBackWholeSubmission() throws Exception {
        jdbc.execute("ALTER TABLE preference.outbox_event ADD CONSTRAINT fail_test CHECK (aggregate_id <> '" + user + "')");
        try {
            mvc.perform(submit(key, BODY)).andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.error.code").value("SAVE_FAILED"));
            for (String table : List.of("onboarding", "user_constraint", "command_receipt", "outbox_event", "user_preference")) {
                assertThat(count(table)).isZero();
            }
        } finally {
            jdbc.execute("ALTER TABLE preference.outbox_event DROP CONSTRAINT fail_test");
        }
        mvc.perform(submit(key, BODY)).andExpect(status().isOk());
    }
}
