package com.yorijori.preference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** PREF-I03이 확인하지 못한 알레르기를 404, 500이나 빈 목록으로 알리지 않는지 실제 PostgreSQL로 확인한다. */
@SpringBootTest(properties = {
        "INTERNAL_API_KEY=test-only", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.datasource.password=test-only", "spring.data.redis.password=test-only",
        "management.health.redis.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=2", "spring.datasource.hikari.minimum-idle=0",
        "spring.datasource.hikari.connection-timeout=1000"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
@ExtendWith(OutputCaptureExtension.class)
@Tag("postgres")
class AllergenErrorsPostgresTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");

    private static final String DICTIONARY = "ADR-0001-2026-12-18-FINAL";
    private static final String RAW = "직접입력-원문-확인용";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired JsonMapper json;

    private final String user = UUID.randomUUID().toString();

    private MockHttpServletResponse call(String path) throws Exception {
        return mvc.perform(get("/internal/v1/users/{id}/" + path, user).header("X-Internal-Key", "test-only"))
                .andReturn().getResponse();
    }

    private JsonNode data() throws Exception {
        var response = call("allergens");
        assertThat(response.getStatus()).isEqualTo(200);
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    private void assertError(String path, int status, String code) throws Exception {
        var response = call(path);
        var body = json.readTree(response.getContentAsByteArray());
        assertThat(response.getStatus()).as(body.toString()).isEqualTo(status);
        assertThat(body.path("error").path("code").asString()).isEqualTo(code);
        // 오류를 확인된 빈 목록으로 읽을 수 없어야 한다.
        assertThat(body.path("data").isMissingNode() || body.path("data").isNull()).isTrue();
        assertThat(body.toString()).doesNotContain(user, RAW, "user_preference", "SELECT", "SQL");
    }

    private void assertNotReady() throws Exception {
        assertError("allergens", 503, "SAFETY_CONTEXT_NOT_READY");
    }

    private void member() {
        jdbc.update("INSERT INTO preference.user_preference(user_id, constraint_version) VALUES (?, 7)", user);
    }

    private void onboarded(String selection) {
        member();
        jdbc.update("""
                INSERT INTO preference.onboarding(user_id,questionnaire_version,shopping_type,usage_contexts,
                    household_size_band,cooking_frequency,favorite_food_ids,allergy_selection_status,completed_at)
                VALUES (?,'test','FAMILY','[]','TWO','WEEKLY_3_5','[]',?,now())
                """, user, selection);
    }

    private void allergen(String id, String raw, String mapping, String dictionary) {
        jdbc.update("""
                INSERT INTO preference.user_constraint(constraint_id,user_id,source_type,target_type,target_id,
                    display_name,raw_input_text,mapping_status,mapping_dictionary_version,status,preference_epoch)
                VALUES (?,?,'DIRECT','ALLERGEN',?,'표시명',?,?,?,'ACTIVE',0)
                """, UUID.randomUUID().toString(), user, id, raw, mapping, dictionary);
    }

    private int rows() {
        return jdbc.queryForObject("SELECT count(*) FROM preference.user_preference WHERE user_id=?", Integer.class, user);
    }

    @Test
    void memberWithoutPreferenceRowIsNotReadyAndNothingIsCreated() throws Exception {
        assertNotReady();
        assertThat(rows()).isZero();
        // PREF-I04는 같은 회원을 미완료로 답한다.
        var status = call("onboarding-status");
        assertThat(status.getStatus()).isEqualTo(200);
        assertThat(json.readTree(status.getContentAsByteArray()).path("data").path("onboardingCompleted").asBoolean(true))
                .isFalse();
    }

    @Test
    void memberWithRowButNoAnswerIsNotReady() throws Exception {
        member();
        assertNotReady();
    }

    @Test
    void onlyExplicitNoneIsAnEmptyList() throws Exception {
        onboarded("NONE");
        var data = data();
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("allergenCodes", "customAllergens",
                "dictionaryVersion", "constraintVersion");
        assertThat(data.path("allergenCodes").isArray()).isTrue();
        assertThat(data.path("allergenCodes")).isEmpty();
        assertThat(data.path("customAllergens").isArray()).isTrue();
        assertThat(data.path("customAllergens")).isEmpty();
        assertThat(data.path("dictionaryVersion").asString()).isEqualTo(DICTIONARY);
        assertThat(data.path("constraintVersion").asString()).isEqualTo("7");
    }

    @Test
    void selectedWithoutAnyAllergenIsNotReady() throws Exception {
        onboarded("SELECTED");
        assertNotReady();
    }

    @Test
    void mappedStandardCodeKeepsCodeAndVersions() throws Exception {
        onboarded("SELECTED");
        allergen("MILK", null, "MAPPED", DICTIONARY);
        var data = data();
        assertThat(data.path("allergenCodes")).hasSize(1);
        assertThat(data.path("allergenCodes").get(0).asString()).isEqualTo("MILK");
        assertThat(data.path("dictionaryVersion").asString()).isEqualTo(DICTIONARY);
        assertThat(data.path("constraintVersion").asString()).isEqualTo("7");
    }

    @Test
    void unmappedInputOrOtherDictionaryIsNotReady(CapturedOutput output) throws Exception {
        onboarded("SELECTED");
        allergen("MILK", null, "MAPPED", DICTIONARY);
        allergen(null, RAW, "UNMAPPED", null);
        assertNotReady();
        assertThat(output.getAll()).doesNotContain(RAW);
        jdbc.update("DELETE FROM preference.user_constraint WHERE user_id=?", user);
        allergen("MILK", null, "MAPPED", "other-version");
        assertNotReady();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void withdrawnAccountStaysNotFound(boolean hasRow) throws Exception {
        if (hasRow) onboarded("NONE");
        jdbc.update("""
                INSERT INTO preference.privacy_operation(withdrawal_request_id,user_id,source_lifecycle_key,state)
                VALUES (?,?,?,'BLOCKED')
                """, UUID.randomUUID().toString(), user, user);
        assertError("allergens", 404, "USER_NOT_FOUND");
        assertError("onboarding-status", 404, "USER_NOT_FOUND");
    }

    @ParameterizedTest
    @ValueSource(strings = {"onboarding", "user_constraint", "privacy_operation"})
    void queryFailureIsNotReadyAndHidesDetails(String table, CapturedOutput output) throws Exception {
        onboarded("NONE");
        jdbc.execute("ALTER TABLE preference." + table + " RENAME TO unavailable_for_test");
        try {
            assertNotReady();
        } finally {
            jdbc.execute("ALTER TABLE preference.unavailable_for_test RENAME TO " + table);
        }
        assertThat(output.getAll()).doesNotContain(user, "unavailable_for_test", "BadSqlGrammarException");
        assertThat(data().path("allergenCodes")).isEmpty();
    }

    @Test
    void connectionFailureBeforeTheTransactionIsNotReady() throws Exception {
        onboarded("NONE");
        // 풀의 연결을 모두 빌려 트랜잭션을 시작하지 못하게 한다. 다른 시험의 컨테이너는 건드리지 않는다.
        try (var first = dataSource.getConnection(); var second = dataSource.getConnection()) {
            assertThat(first).isNotSameAs(second);
            assertNotReady();
            assertError("onboarding-status", 503, "PROFILE_READ_UNAVAILABLE");
        }
        assertThat(data().path("allergenCodes")).isEmpty();
    }

    @Test
    void internalKeyIsCheckedFirst() throws Exception {
        assertThat(mvc.perform(get("/internal/v1/users/{id}/allergens", user)).andReturn().getResponse().getStatus())
                .isEqualTo(401);
    }
}
