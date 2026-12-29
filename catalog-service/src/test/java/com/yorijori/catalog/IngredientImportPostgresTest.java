package com.yorijori.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.yorijori.catalog.config.IngredientImportProperties;
import com.yorijori.catalog.domain.ReviewedIngredients;
import com.yorijori.catalog.dto.IngredientImportResult;
import com.yorijori.catalog.exception.IngredientImportException;
import com.yorijori.catalog.repository.IngredientImportRepository;
import com.yorijori.catalog.repository.RecommendationSourceRepository;
import com.yorijori.catalog.repository.SearchRepository;
import com.yorijori.catalog.service.IngredientImportRunner;
import com.yorijori.catalog.service.IngredientImporter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {"INTERNAL_API_KEY=test-only-key", "spring.cloud.config.enabled=false", "eureka.client.enabled=false",
        "spring.data.redis.password=test-only-not-used", "management.health.redis.enabled=false",
        "catalog.recommendation.publish-schedule-enabled=false"})
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class IngredientImportPostgresTest {
    private static final String SHRIMP = """
            {"semanticId":"SEM-SHRIMP","canonicalName":"새우","approvalStatus":"APPROVED","aliases":["shrimp"]}""";
    private static final String MILK = """
            {"semanticId":"SEM-MILK","canonicalName":"우유","approvalStatus":"APPROVED"}""";
    private static final String CRAB = """
            {"semanticId":"SEM-CRAB","canonicalName":"홍게","approvalStatus":"UNAPPROVED"}""";
    private static final String LINKED = product("001", "새우(국산), 우유", "SEM-SHRIMP", "새우(국산)", "SEM-MILK", "우유");
    private static final String EMPTY = product("01", "정제수");
    private static final String UNKNOWN = """
            {"productId":"1","reviewStatus":"UNVERIFIED","ingredients":[{"semanticId":"SEM-SHRIMP","evidenceText":"상품명"}]}""";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "catalog");
    @Autowired JdbcTemplate jdbc;
    @Autowired IngredientImporter importer;
    @Autowired IngredientImportRepository repository;
    @Autowired RecommendationSourceRepository source;
    @Autowired SearchRepository search;
    @TempDir Path directory;

    @BeforeEach
    void seed() {
        jdbc.execute("""
                TRUNCATE catalog.product, catalog.ingredient, catalog.dictionary_release, catalog.category,
                    catalog.catalog_release, catalog.catalog_release_item, catalog.recommendation_publication CASCADE;
                INSERT INTO catalog.dictionary_release VALUES ('attribute-1',repeat('b',64),'PUBLISHED'),('draft',repeat('c',64),'DRAFT');
                INSERT INTO catalog.attribute_definition VALUES ('9817','attribute-1','s','ingredient','새우','새우',true,'ingredient');
                INSERT INTO catalog.product(product_id,name,catalog_version,deleted_at) VALUES
                    ('001','A','batch-1',null),('01','B','batch-1',null),('1','C','batch-1',null),('x','삭제','batch-1',now());
                """);
    }

    @AfterEach
    void dropTrigger() {
        jdbc.execute("DROP TRIGGER IF EXISTS fail_item ON catalog.catalog_release_item");
    }

    private static String product(String id, String label, String... links) {
        var items = new ArrayList<String>();
        for (int i = 0; i < links.length; i += 2) {
            items.add("{\"semanticId\":\"" + links[i] + "\",\"evidenceText\":\"" + links[i + 1] + "\"}");
        }
        return "{\"productId\":\"" + id + "\",\"reviewStatus\":\"VERIFIED\",\"labelText\":\"" + label
                + "\",\"reviewer\":\"reviewer-1\",\"reviewedAt\":\"2026-12-29T00:00:00Z\",\"ingredients\":[" + String.join(",", items) + "]}";
    }

    private static String file(String dictionary, List<String> ingredients, String... products) {
        return "{\"schemaVersion\":\"ingredient-import-1\",\"dictionaryVersion\":\"" + dictionary + "\",\"catalogVersion\":\"batch-1\","
                + "\"ingredients\":[" + String.join(",", ingredients) + "],\"products\":[" + String.join(",", products) + "]}";
    }

    private static String full() {
        return file("attribute-1", List.of(SHRIMP, MILK, CRAB), LINKED, EMPTY, UNKNOWN);
    }

    private static String sha256(String content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
    }

    private IngredientImportResult load(String content) throws Exception {
        return importer.importFile(content.getBytes(StandardCharsets.UTF_8), sha256(content));
    }

    /** 재료 관련 표 전체. 실패와 재실행에서 바뀐 것이 없는지 비교한다. */
    private List<Map<String, Object>> state() {
        return jdbc.queryForList("""
                SELECT 'i' t, to_jsonb(i)::text v FROM catalog.ingredient i UNION ALL
                SELECT 'a', to_jsonb(a)::text FROM catalog.ingredient_alias a UNION ALL
                SELECT 'l', to_jsonb(l)::text FROM catalog.product_ingredient l UNION ALL
                SELECT 'r', to_jsonb(r)::text FROM catalog.catalog_release r UNION ALL
                SELECT 'p', to_jsonb(p)::text FROM catalog.catalog_release_item p ORDER BY 1, 2
                """);
    }

    private String status(String version, String productId) {
        return jdbc.queryForObject("SELECT payload->>'ingredientInfoStatus' FROM catalog.catalog_release_item WHERE catalog_version=? AND product_id=?",
                String.class, version, productId);
    }

    @Test
    void loadsApprovedRowsForExistingReaders() throws Exception {
        var result = load(full());

        assertThat(result).isEqualTo(new IngredientImportResult("ingredient-" + sha256(full()), 2, 1, 1, 2, 1, 2, 1, 5));
        assertThat(jdbc.queryForList("SELECT semantic_id FROM catalog.ingredient ORDER BY 1", String.class)).containsExactly("SEM-MILK", "SEM-SHRIMP");
        assertThat(jdbc.queryForObject("SELECT evidence::text FROM catalog.product_ingredient WHERE semantic_id='SEM-SHRIMP'", String.class))
                .contains("INGREDIENT_LABEL", "새우(국산)", "reviewer-1", "2026-12-29T00:00:00Z");
        // 추천용 발행판, 조합용 후보 검색이 읽는 값
        assertThat(source.reviewedIngredients("attribute-1", "batch-1")).isEqualTo(new ReviewedIngredients(
                Map.of("001", List.of("SEM-MILK", "SEM-SHRIMP"), "01", List.of()), null));
        assertThat(search.ingredientProducts("shrimp", "attribute-1")).containsExactly("001");
        // 연결이 없는 두 상품도 확인된 빈 목록과 미확인으로 구분된다.
        assertThat(status(result.version(), "001")).isEqualTo("COMPLETE");
        assertThat(status(result.version(), "01")).isEqualTo("COMPLETE");
        assertThat(status(result.version(), "1")).isEqualTo("INCOMPLETE");
        // 속성 사전의 해시는 취향서비스가 대조하는 값이라 바꾸지 않는다.
        assertThat(jdbc.queryForObject("SELECT content_sha256 FROM catalog.dictionary_release WHERE dictionary_version='attribute-1'", String.class))
                .isEqualTo("b".repeat(64));
    }

    @Test
    void reloadingTheSameFileChangesNothing() throws Exception {
        load(full());
        var before = state();
        assertThat(load(full()).changedRows()).isZero();
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void replacesWithNewFileAndCanGoBack() throws Exception {
        var first = load(full());
        var loaded = jdbc.queryForList("SELECT * FROM catalog.product_ingredient ORDER BY 1, 2");
        String next = file("attribute-1", List.of(MILK), product("001", "우유", "SEM-MILK", "우유"));
        var second = load(next);

        assertThat(repository.currentVersion()).contains(second.version());
        assertThat(jdbc.queryForObject("SELECT active FROM catalog.ingredient WHERE semantic_id='SEM-SHRIMP'", Boolean.class)).isFalse();
        assertThat(search.ingredientProducts("새우", "attribute-1")).isEmpty();
        assertThat(source.reviewedIngredients("attribute-1", "batch-1").byProduct()).isEqualTo(Map.of("001", List.of("SEM-MILK")));

        assertThat(load(full()).changedRows()).isPositive();
        assertThat(repository.currentVersion()).contains(first.version());
        assertThat(jdbc.queryForList("SELECT * FROM catalog.product_ingredient ORDER BY 1, 2")).isEqualTo(loaded);
        assertThat(jdbc.queryForObject("SELECT active FROM catalog.ingredient WHERE semantic_id='SEM-SHRIMP'", Boolean.class)).isTrue();
    }

    @Test
    void rejectedFilesKeepExistingData() throws Exception {
        load(full());
        var before = state();
        for (String bad : List.of(
                file("draft", List.of(MILK), EMPTY),
                file("attribute-1", List.of(MILK), product("x", "우유", "SEM-MILK", "우유")),
                file("attribute-1", List.of(MILK), product("404", "우유")),
                file("attribute-1", List.of(MILK), LINKED),
                file("attribute-1", List.of(CRAB), EMPTY),
                file("attribute-1", List.of(MILK.replace("SEM-MILK", "9817")), EMPTY),
                // 상품 ID를 숫자로 쓰면 앞자리 0이 사라진 다른 상품이 된다.
                file("attribute-1", List.of(MILK), EMPTY.replace("\"01\"", "1")),
                full().replace("approvalStatus", "status"),
                full().replace("\"catalogVersion\"", "\"dictionaryVersion\""),
                "null", "{")) {
            assertThatThrownBy(() -> load(bad)).as(bad).isInstanceOf(IngredientImportException.class);
            assertThat(state()).as(bad).isEqualTo(before);
        }
        assertThatThrownBy(() -> importer.importFile(full().getBytes(StandardCharsets.UTF_8), "a".repeat(64)))
                .isInstanceOf(IngredientImportException.class).hasMessageContaining("해시");
        jdbc.update("UPDATE catalog.catalog_release SET status='REVOKED' WHERE starts_with(catalog_version,'ingredient-')");
        assertThatThrownBy(() -> load(full())).isInstanceOf(IngredientImportException.class).hasMessageContaining("철회");
    }

    @Test
    void databaseFailureAtTheLastStepRollsBackEverything() throws Exception {
        load(full());
        var before = state();
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION catalog.fail_item() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'test'; END $$;
                CREATE TRIGGER fail_item BEFORE INSERT ON catalog.catalog_release_item FOR EACH ROW EXECUTE FUNCTION catalog.fail_item()
                """);
        assertThatThrownBy(() -> load(file("attribute-1", List.of(MILK), EMPTY))).isInstanceOf(DataAccessException.class);
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void concurrentLoadsApplyOnce() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> load(full()));
            var b = pool.submit(() -> load(full()));
            assertThat(List.of(a.get().changedRows(), b.get().changedRows())).containsExactlyInAnyOrder(0, 5);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void runnerLoadsConfiguredFileAndSurvivesFailure() throws Exception {
        Path path = Files.writeString(directory.resolve("ingredients.json"), full());
        new IngredientImportRunner(importer, new IngredientImportProperties(true, path.toString(), "a".repeat(64))).run(null);
        new IngredientImportRunner(importer, new IngredientImportProperties(true, path + ".missing", sha256(full()))).run(null);
        assertThat(repository.currentVersion()).isEmpty();
        new IngredientImportRunner(importer, new IngredientImportProperties(true, path.toString(), sha256(full()))).run(null);
        assertThat(repository.currentVersion()).isPresent();
    }
}
