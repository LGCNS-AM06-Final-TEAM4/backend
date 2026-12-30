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
                INSERT INTO catalog.dictionary_release VALUES ('attribute-1',repeat('b',64),'PUBLISHED'),('draft',repeat('c',64),'DRAFT'),
                    ('allergen-1',repeat('a',64),'PUBLISHED'),('attribute-0',repeat('d',64),'PUBLISHED');
                INSERT INTO catalog.attribute_definition VALUES ('9817','attribute-1','s','ingredient','새우','새우',true,'ingredient'),
                    ('9817','attribute-0','s','ingredient','새우','새우',true,'ingredient');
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
                Map.of("001", List.of("SEM-MILK", "SEM-SHRIMP"), "01", List.of()), null, result.version()));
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
    void appliedContentHashDependsOnlyOnTheFile() throws Exception {
        String hash = "SELECT manifest->>'appliedContentSha256' FROM catalog.catalog_release WHERE catalog_version=?";
        String first = load(full()).version();
        String recorded = jdbc.queryForObject(hash, String.class, first);
        assertThat(recorded).matches("[0-9a-f]{64}");
        String second = load(file("attribute-1", List.of(MILK), EMPTY)).version();
        assertThat(jdbc.queryForObject(hash, String.class, second)).isNotEqualTo(recorded);
        assertThat(repository.appliedContentSha256(first)).isNotEqualTo(recorded);
        // 되돌리면 다른 파일이 남긴 비활성 재료와 관계없이 처음 해시와 같다.
        load(file("attribute-1", List.of(MILK, MILK.replace("SEM-MILK", "SEM-SOY").replace("우유", "대두")), EMPTY));
        load(full());
        assertThat(repository.appliedContentSha256(first)).isEqualTo(recorded);
        assertThat(jdbc.queryForObject(hash, String.class, first)).isEqualTo(recorded);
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
    void dictionaryAndVersionAreCheckedEvenWithoutProducts() throws Exception {
        load(full());
        jdbc.update("INSERT INTO catalog.product_attribute VALUES ('001','attribute-1','9817',null)");
        var before = state();
        // 알레르기 사전, 상품이 쓰지 않는 이전 속성 사전
        for (String dictionary : List.of("allergen-1", "attribute-0")) {
            assertThatThrownBy(() -> load(file(dictionary, List.of(MILK), EMPTY))).as(dictionary)
                    .isInstanceOf(IngredientImportException.class).hasMessageContaining("속성 사전이 아님");
        }
        assertThatThrownBy(() -> load(file("attribute-1", List.of(MILK)).replace("batch-1", "batch-0")))
                .isInstanceOf(IngredientImportException.class).hasMessageContaining("버전");
        assertThat(state()).isEqualTo(before);
        // 버전이 맞으면 전체 상태 파일이라 연결을 지운다.
        load(file("attribute-1", List.of(MILK)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM catalog.product_ingredient", Integer.class)).isZero();
    }

    /** 변경분 조회에 나올 상품. 조회한 뒤 모두 예전 시각으로 되돌린다. */
    private List<String> touched() {
        var ids = jdbc.queryForList("SELECT product_id FROM catalog.product WHERE updated_at > '2020-01-01' ORDER BY product_id COLLATE \"C\"", String.class);
        jdbc.update("UPDATE catalog.product SET updated_at='2020-01-01'");
        return ids;
    }

    @Test
    void onlyProductsWhoseIngredientsChangedAreMarkedUpdated() throws Exception {
        touched();
        load(full());
        assertThat(touched()).containsExactly("001");
        load(full());
        assertThat(touched()).isEmpty();
        // 추가와 삭제
        String moved = file("attribute-1", List.of(SHRIMP, MILK), product("001", "새우(국산)", "SEM-SHRIMP", "새우(국산)"),
                product("01", "우유", "SEM-MILK", "우유"));
        load(moved);
        assertThat(touched()).containsExactly("001", "01");
        // 연결은 그대로이고 재료 이름만 바뀌면 그 재료를 쓰는 상품과 대표 재료인 상품이 나온다.
        jdbc.update("UPDATE catalog.ingredient SET canonical_name='옛 우유' WHERE semantic_id='SEM-MILK'");
        jdbc.update("UPDATE catalog.product SET semantic_id='SEM-MILK', updated_at='2020-01-01' WHERE product_id='1'");
        load(moved);
        assertThat(touched()).containsExactly("01", "1");
        // 실패한 적재는 바꾸지 않는다.
        assertThatThrownBy(() -> load(file("draft", List.of(MILK)))).isInstanceOf(IngredientImportException.class);
        assertThat(touched()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT max(source_revision) FROM catalog.product", Long.class)).isZero();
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
