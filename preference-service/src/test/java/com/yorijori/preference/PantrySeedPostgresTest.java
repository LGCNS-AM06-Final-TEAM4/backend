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

    /**
     * 시드가 스키마 전체에 적용되므로 테스트마다 DB를 따로 만든다.
     * 관리자로 돌리면 권한 오류를 놓치므로 AWS(db_init.sh)·로컬(01-schemas.sh)과 같은 권한의 서비스 계정으로 접속한다.
     */
    private static DriverManagerDataSource database() {
        String name = "seed_" + UUID.randomUUID().toString().replace("-", "");
        String url = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/" + name;
        var server = new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()));
        server.execute("CREATE DATABASE " + name);
        if (server.queryForObject("SELECT count(*) FROM pg_roles WHERE rolname='preference_svc'", Integer.class) == 0) {
            server.execute("CREATE ROLE preference_svc LOGIN PASSWORD 'test-only'");
        }
        var admin = new JdbcTemplate(new DriverManagerDataSource(url, postgres.getUsername(), postgres.getPassword()));
        admin.execute("REVOKE ALL ON DATABASE " + name + " FROM PUBLIC");
        admin.execute("REVOKE ALL ON SCHEMA public FROM PUBLIC");
        admin.execute("CREATE SCHEMA preference AUTHORIZATION preference_svc");
        admin.execute("GRANT CONNECT ON DATABASE " + name + " TO preference_svc");
        return new DriverManagerDataSource(url, "preference_svc", "test-only");
    }

    private void migrate(String target) {
        Flyway.configure().dataSource(source).schemas("preference").defaultSchema("preference")
                .target(target).load().migrate();
    }

    private int count(String where) {
        return db.queryForObject("SELECT count(*) FROM preference.pantry_item WHERE " + where, Integer.class);
    }

    private boolean workTableRemains() {
        return db.queryForObject("SELECT to_regclass('preference.pantry_seed') IS NOT NULL", Boolean.class);
    }

    @Test
    void emptyDatabaseGetsReviewedList() {
        assertThat(db.queryForObject("SELECT has_database_privilege(current_database(), 'TEMP')", Boolean.class)).isFalse();
        migrate("4");
        migrate("4");

        assertThat(count("active AND dictionary_version='pantry-v1' AND semantic_id IS NULL")).isEqualTo(25);
        assertThat(count("true")).isEqualTo(25);
        assertThat(count("category='BASIC'")).isEqualTo(12);
        assertThat(count("category='PASTE'")).isEqualTo(4);
        assertThat(count("category='POWDER_SAUCE'")).isEqualTo(9);
        assertThat(workTableRemains()).isFalse();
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
        assertThat(workTableRemains()).isFalse();
    }
}
