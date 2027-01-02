package com.yorijori.preference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "spring.cloud.config.enabled=false",
        "eureka.client.enabled=false",
        "spring.data.redis.password=test-only-not-used",
        "management.health.redis.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
@Transactional
class PreferenceSchemaPostgresTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "preference");

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void createUser() {
        jdbc.update("INSERT INTO preference.user_preference (user_id) VALUES ('u')");
    }

    @Test
    void flywayInstalledPreferenceSchema() {
        assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo("preference");
        assertThat(jdbc.queryForList("""
                SELECT version FROM preference.flyway_schema_history
                WHERE success AND version IS NOT NULL ORDER BY installed_rank
                """, String.class)).startsWith("1", "2");
    }

    @Test
    void guidePrimaryKeyStartsWithUserAndSeparatesAccountLifetimes() {
        assertThat(jdbc.queryForObject("""
                SELECT pg_get_constraintdef(oid) FROM pg_constraint
                WHERE conrelid = 'preference.user_guide_history'::regclass AND contype = 'p'
                """, String.class)).isEqualTo("PRIMARY KEY (user_id, source_lifecycle_key, guide_code)");
        String insert = """
                INSERT INTO preference.user_guide_history (user_id, source_lifecycle_key, guide_code)
                VALUES ('u', ?, 'HOME_INTRO')
                """;
        jdbc.update(insert, "first");
        jdbc.update(insert, "second");
        assertThatThrownBy(() -> jdbc.update(insert, "second")).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void guideRequiresExistingUser() {
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO preference.user_guide_history (user_id, source_lifecycle_key, guide_code)
                VALUES ('missing', 'first', 'HOME_INTRO')
                """)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void guideTokenCannotBeReusedAcrossGuides() {
        String insert = """
                INSERT INTO preference.user_guide_history (user_id, source_lifecycle_key, guide_code, claim_token)
                VALUES ('u', 'first', ?, 'token')
                """;
        jdbc.update(insert, "FIRST_UNLOCK_MODAL");
        assertThatThrownBy(() -> jdbc.update(insert, "TASTE_TAB_COACHMARK")).isInstanceOf(DuplicateKeyException.class);
    }

    @ParameterizedTest
    @CsvSource({
            "UNKNOWN,,false",
            "HOME_INTRO,UNKNOWN,true",
            "HOME_INTRO,COMPLETED,false",
            "HOME_INTRO,,true"
    })
    void guideRejectsInvalidCodesAndIncompleteTermination(String code, String action, boolean timed) {
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO preference.user_guide_history
                    (user_id, source_lifecycle_key, guide_code, terminal_action, terminal_at)
                VALUES ('u', 'first', ?, ?, CASE WHEN ? THEN CURRENT_TIMESTAMP END)
                """, code, action, timed)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @ParameterizedTest
    @CsvSource({
            "UNMAPPED,salt,",
            "UNMAPPED,,v1",
            "MAPPED,salt,v2",
            "MAPPED,,",
            "UNKNOWN,,"
    })
    void pantryMappingRequiresACompleteMatchingDictionaryKey(String status, String item, String version) {
        // 운영 표준 목록과 섞이지 않게 이 테스트의 사전만 쓴다.
        jdbc.update("DELETE FROM preference.pantry_item WHERE dictionary_version='pantry-v1'");
        jdbc.update("""
                INSERT INTO preference.pantry_item (pantry_item_id, name, category, dictionary_version)
                VALUES ('salt', '소금', '조미료', 'v1')
                """);
        String insert = """
                INSERT INTO preference.pantry_input_entry
                    (entry_id, user_id, raw_text, search_key, normalization_policy_version,
                     mapping_status, pantry_item_id, dictionary_version)
                VALUES (?, 'u', '소금', '소금', 'n1', ?, ?, ?)
                """;
        jdbc.update(insert, "raw", "UNMAPPED", null, null);
        jdbc.update(insert, "mapped", "MAPPED", "salt", "v1");
        assertThatThrownBy(() -> jdbc.update(insert, "invalid", status, item, version))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @ParameterizedTest
    @CsvSource({"-1,1", "0,0"})
    void pantryRejectsInvalidRevisions(long mappingRevision, long entryRevision) {
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO preference.pantry_input_entry
                    (entry_id, user_id, raw_text, search_key, normalization_policy_version,
                     mapping_revision, entry_revision)
                VALUES ('entry', 'u', '소금', '소금', 'n1', ?, ?)
                """, mappingRevision, entryRevision))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @ParameterizedTest
    @CsvSource({",,", "UNKNOWN,,", "MAPPED,,v1", "MAPPED,milk,", "UNMAPPED,milk,", "REVIEW_REQUIRED,,v1"})
    void rawAllergyRequiresConsistentMappingEvidence(String status, String target, String version) {
        String insert = """
                INSERT INTO preference.user_constraint
                    (constraint_id, user_id, source_type, target_type, display_name, status,
                     raw_input_text, mapping_status, target_id, mapping_dictionary_version)
                VALUES (?, 'u', 'DIRECT', 'ALLERGEN', '우유', 'ACTIVE', '우유', ?, ?, ?)
                """;
        jdbc.update(insert, "raw", "UNMAPPED", null, null);
        jdbc.update(insert, "mapped", "MAPPED", "milk", "v1");
        assertThatThrownBy(() -> jdbc.update(insert, "invalid", status, target, version))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
