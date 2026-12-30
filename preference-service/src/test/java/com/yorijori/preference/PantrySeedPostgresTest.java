package com.yorijori.preference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 조미료 표준 목록 시드(V4)를 빈 DB와 이미 값이 있는 DB에서 확인한다. */
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class PantrySeedPostgresTest {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine");

    private static final String INSERT = """
            INSERT INTO preference.pantry_item(pantry_item_id,name,category,dictionary_version,active)
            VALUES (?,?,'BASIC','pantry-v1',?)
            """;
    private final DriverManagerDataSource source = database();
    private final JdbcTemplate db = new JdbcTemplate(source);

    /** 시드가 스키마 전체에 적용되므로 테스트마다 DB를 따로 만든다. */
    private static DriverManagerDataSource database() {
        String name = "seed_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword())).execute("CREATE DATABASE " + name);
        return new DriverManagerDataSource("jdbc:postgresql://" + postgres.getHost() + ":"
                + postgres.getMappedPort(5432) + "/" + name, postgres.getUsername(), postgres.getPassword());
    }

    private void migrate(String target) {
        Flyway.configure().dataSource(source).schemas("preference").defaultSchema("preference")
                .target(target).load().migrate();
    }

    private int count(String where) {
        return db.queryForObject("SELECT count(*) FROM preference.pantry_item WHERE " + where, Integer.class);
    }

    @Test
    void emptyDatabaseGetsReviewedList() {
        migrate("4");
        migrate("4");

        assertThat(count("active AND dictionary_version='pantry-v1' AND semantic_id IS NULL")).isEqualTo(25);
        assertThat(count("true")).isEqualTo(25);
        assertThat(count("category='BASIC'")).isEqualTo(12);
        assertThat(count("category='PASTE'")).isEqualTo(4);
        assertThat(count("category='POWDER_SAUCE'")).isEqualTo(9);
    }

    @Test
    void keepsSameAndUnrelatedRows() {
        migrate("2");
        db.update(INSERT, "salt", "소금", true);
        db.update(INSERT, "other", "다른 재료", false);

        migrate("4");

        assertThat(count("true")).isEqualTo(26);
        assertThat(count("pantry_item_id='other' AND NOT active")).isEqualTo(1);
    }

    @Test
    void differentExistingRowStopsWithoutPartialSeed() {
        migrate("2");
        db.update(INSERT, "salt", "천일염", true);

        assertThatThrownBy(() -> migrate("4")).isInstanceOf(FlywayException.class).hasMessageContaining("salt");

        assertThat(count("true")).isEqualTo(1);
        assertThat(count("name='천일염'")).isEqualTo(1);
    }
}
