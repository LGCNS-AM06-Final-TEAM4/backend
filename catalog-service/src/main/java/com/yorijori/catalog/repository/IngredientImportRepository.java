package com.yorijori.catalog.repository;

import com.yorijori.catalog.domain.IngredientImportPlan.Current;
import com.yorijori.catalog.domain.IngredientImportPlan.Ingredient;
import com.yorijori.catalog.domain.IngredientImportPlan.Link;
import com.yorijori.catalog.domain.IngredientImportPlan.Review;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/** 검수한 재료사전의 저장. 각 sync 메서드는 표를 파일과 같게 맞추고 바뀐 행 수를 준다. */
@Repository
@RequiredArgsConstructor
public class IngredientImportRepository {
    /** catalog_release에는 상품 적재 배치와 추천용 발행판(rec-)도 있어 버전 앞글자로 구분한다. */
    public static final String PREFIX = "ingredient-";
    private final JdbcClient jdbc;
    private final JsonMapper json;

    public record AliasRow(String aliasId, String semanticId, String aliasName, String normalizedAlias) {}

    /** 여러 서버가 동시에 적재하지 않게 한다. 트랜잭션이 끝나면 풀린다. */
    public void lock() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('catalog.ingredient-import'))").query((rs, row) -> 1).single();
    }

    public Current current(String dictionaryVersion) {
        boolean published = jdbc.sql("""
                SELECT count(*) FROM catalog.dictionary_release WHERE dictionary_version = :v AND status = 'PUBLISHED'
                """).param("v", dictionaryVersion).query(Integer.class).single() == 1;
        // 알레르기 사전도 dictionary_release에 PUBLISHED로 있다. 상품이 쓰지 않는 사전에 재료를 넣으면 추천용 발행이 멈춘다.
        boolean attributeDictionary = jdbc.sql("""
                WITH used AS (SELECT DISTINCT a.dictionary_version FROM catalog.product_attribute a
                                JOIN catalog.product p USING (product_id) WHERE p.deleted_at IS NULL)
                SELECT EXISTS (SELECT 1 FROM catalog.attribute_definition WHERE dictionary_version = :v)
                       AND (NOT EXISTS (SELECT 1 FROM used) OR EXISTS (SELECT 1 FROM used WHERE dictionary_version = :v))
                """).param("v", dictionaryVersion).query(Boolean.class).single();
        return new Current(published, attributeDictionary,
                map("SELECT product_id, catalog_version FROM catalog.product WHERE deleted_at IS NULL"),
                Set.copyOf(jdbc.sql("SELECT DISTINCT attribute_id FROM catalog.attribute_definition").query(String.class).list()),
                map("SELECT semantic_id, normalized_name FROM catalog.ingredient"));
    }

    /** 파일에 없는 재료는 상품과 과거 제약이 가리킬 수 있어 지우지 않고 비활성으로 바꾼다. */
    public int syncIngredients(String dictionaryVersion, List<Ingredient> rows) {
        String data = json.writeValueAsString(rows);
        return jdbc.sql("""
                UPDATE catalog.ingredient SET active = false
                 WHERE active AND semantic_id NOT IN (SELECT x->>'semanticId' FROM jsonb_array_elements(:rows::jsonb) x)
                """).param("rows", data).update()
                + jdbc.sql("""
                INSERT INTO catalog.ingredient AS i (semantic_id, canonical_name, normalized_name, dictionary_version, active)
                SELECT x->>'semanticId', x->>'canonicalName', x->>'normalizedName', :v, true
                  FROM jsonb_array_elements(:rows::jsonb) x
                ON CONFLICT (semantic_id) DO UPDATE SET canonical_name = EXCLUDED.canonical_name,
                       normalized_name = EXCLUDED.normalized_name, dictionary_version = EXCLUDED.dictionary_version, active = true
                 WHERE (i.canonical_name, i.normalized_name, i.dictionary_version, i.active) IS DISTINCT FROM
                       (EXCLUDED.canonical_name, EXCLUDED.normalized_name, EXCLUDED.dictionary_version, true)
                """).param("rows", data).param("v", dictionaryVersion).update();
    }

    public int syncAliases(List<AliasRow> rows) {
        String data = json.writeValueAsString(rows);
        return jdbc.sql("""
                DELETE FROM catalog.ingredient_alias
                 WHERE alias_id NOT IN (SELECT x->>'aliasId' FROM jsonb_array_elements(:rows::jsonb) x)
                """).param("rows", data).update()
                + jdbc.sql("""
                INSERT INTO catalog.ingredient_alias AS a (alias_id, semantic_id, alias_name, normalized_alias)
                SELECT x->>'aliasId', x->>'semanticId', x->>'aliasName', x->>'normalizedAlias'
                  FROM jsonb_array_elements(:rows::jsonb) x
                ON CONFLICT (alias_id) DO UPDATE SET semantic_id = EXCLUDED.semantic_id,
                       alias_name = EXCLUDED.alias_name, normalized_alias = EXCLUDED.normalized_alias
                 WHERE (a.semantic_id, a.alias_name, a.normalized_alias) IS DISTINCT FROM
                       (EXCLUDED.semantic_id, EXCLUDED.alias_name, EXCLUDED.normalized_alias)
                """).param("rows", data).update();
    }

    public int syncLinks(List<Link> rows) {
        String data = json.writeValueAsString(rows);
        return jdbc.sql("""
                DELETE FROM catalog.product_ingredient WHERE (product_id, semantic_id) NOT IN (
                       SELECT x->>'productId', x->>'semanticId' FROM jsonb_array_elements(:rows::jsonb) x)
                """).param("rows", data).update()
                + jdbc.sql("""
                INSERT INTO catalog.product_ingredient AS l (product_id, semantic_id, evidence)
                SELECT x->>'productId', x->>'semanticId', x->'evidence' FROM jsonb_array_elements(:rows::jsonb) x
                ON CONFLICT (product_id, semantic_id) DO UPDATE SET evidence = EXCLUDED.evidence
                 WHERE l.evidence IS DISTINCT FROM EXCLUDED.evidence
                """).param("rows", data).update();
    }

    /** 상품 조회(API-CAT-I01·I03)에 나오는 상품별 재료. 재료 정보가 나오지 않는 상품은 없다. */
    public Map<String, String> visibleIngredients() {
        return map("""
                SELECT x.product_id, jsonb_agg(jsonb_build_array(x.kind, i.semantic_id, i.canonical_name, i.dictionary_version)
                                               ORDER BY x.kind, i.semantic_id)::text
                  FROM (SELECT product_id, semantic_id, 'link' AS kind FROM catalog.product_ingredient
                        UNION ALL
                        SELECT product_id, semantic_id, 'main' FROM catalog.product WHERE semantic_id IS NOT NULL) x
                  JOIN catalog.ingredient i ON i.semantic_id = x.semantic_id AND i.active
                  JOIN catalog.dictionary_release d ON d.dictionary_version = i.dictionary_version AND d.status = 'PUBLISHED'
                 GROUP BY x.product_id
                """);
    }

    /** 변경분 조회(API-CAT-I03 updatedSince)에 나오게 한다. source_revision은 원천 데이터의 버전이라 바꾸지 않는다. */
    public void touchProducts(Set<String> productIds) {
        jdbc.sql("""
                UPDATE catalog.product SET updated_at = clock_timestamp()
                 WHERE product_id IN (SELECT jsonb_array_elements_text(:ids::jsonb))
                """).param("ids", json.writeValueAsString(productIds)).update();
    }

    public Optional<String> releaseStatus(String version) {
        return jdbc.sql("SELECT status FROM catalog.catalog_release WHERE catalog_version = :v")
                .param("v", version).query(String.class).optional();
    }

    /**
     * 마지막에 적재한 파일의 기록. 상품별 확인 상태는 이 버전의 catalog_release_item에 있다.
     * 철회해도 연결 데이터는 그대로라서 철회한 기록도 준다. 쓰는 쪽이 상태를 확인한다.
     */
    public Optional<String> currentVersion() {
        return jdbc.sql("""
                SELECT catalog_version FROM catalog.catalog_release
                 WHERE starts_with(catalog_version, :prefix) AND published_at IS NOT NULL
                 ORDER BY published_at DESC LIMIT 1
                """).param("prefix", PREFIX).query(String.class).optional();
    }

    public void insertRelease(String version, Object manifest, List<Review> reviews) {
        jdbc.sql("""
                INSERT INTO catalog.catalog_release (catalog_version, manifest, status, published_at)
                VALUES (:v, :manifest::jsonb, 'PUBLISHED', clock_timestamp())
                """).param("v", version).param("manifest", json.writeValueAsString(manifest)).update();
        syncReviews(version, reviews);
    }

    /** 같은 파일의 기록이면 내용도 같다. 재료 ID를 남기지 않던 이전 기록은 같은 파일을 다시 적재할 때 채운다. */
    public void syncReviews(String version, List<Review> reviews) {
        jdbc.sql("""
                INSERT INTO catalog.catalog_release_item AS r (catalog_version, product_id, payload)
                SELECT :v, x->>'productId', x - 'productId' FROM jsonb_array_elements(:rows::jsonb) x
                ON CONFLICT (catalog_version, product_id) DO UPDATE SET payload = EXCLUDED.payload
                 WHERE r.payload IS DISTINCT FROM EXCLUDED.payload
                """).param("v", version).param("rows", json.writeValueAsString(reviews)).update();
    }

    /**
     * 현재 재료·별칭·연결과 이 버전의 검수 기록 전체의 해시. 같은 파일을 적재한 직후에는 항상 같다.
     * 비활성 재료는 이전에 적재한 파일에 따라 달라지므로 넣지 않는다.
     */
    public String appliedContentSha256(String version) {
        return jdbc.sql("""
                SELECT encode(sha256(convert_to(jsonb_build_object(
                    'ingredients', (SELECT jsonb_agg(jsonb_build_array(semantic_id, canonical_name, normalized_name, dictionary_version)
                                                     ORDER BY semantic_id COLLATE "C") FROM catalog.ingredient WHERE active),
                    'aliases', (SELECT jsonb_agg(jsonb_build_array(alias_id, semantic_id, alias_name, normalized_alias)
                                                 ORDER BY alias_id COLLATE "C") FROM catalog.ingredient_alias),
                    'links', (SELECT jsonb_agg(jsonb_build_array(product_id, semantic_id, evidence)
                                               ORDER BY product_id COLLATE "C", semantic_id COLLATE "C") FROM catalog.product_ingredient),
                    'reviews', (SELECT jsonb_agg(jsonb_build_array(product_id, payload) ORDER BY product_id COLLATE "C")
                                  FROM catalog.catalog_release_item WHERE catalog_version = :v))::text, 'UTF8')), 'hex')
                """).param("v", version).query(String.class).single();
    }

    /** 적재를 마친 내용의 해시를 남긴다. 한 번 남긴 값은 바꾸지 않고, 해시를 남기지 않던 이전 기록만 다시 적재할 때 채운다. */
    public void recordAppliedContent(String version) {
        jdbc.sql("""
                UPDATE catalog.catalog_release SET manifest = manifest || jsonb_build_object('appliedContentSha256', :hash::text)
                 WHERE catalog_version = :v AND manifest->>'appliedContentSha256' IS NULL
                """).param("v", version).param("hash", appliedContentSha256(version)).update();
    }

    /** 이전 파일로 되돌린 경우 그 기록을 다시 현재 기록으로 쓴다. */
    public void touchRelease(String version) {
        jdbc.sql("UPDATE catalog.catalog_release SET published_at = clock_timestamp() WHERE catalog_version = :v")
                .param("v", version).update();
    }

    private Map<String, String> map(String sql) {
        Map<String, String> result = new HashMap<>();
        jdbc.sql(sql).query((RowCallbackHandler) rs -> result.put(rs.getString(1), rs.getString(2)));
        return result;
    }
}
