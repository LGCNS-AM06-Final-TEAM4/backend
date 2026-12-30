package com.yorijori.catalog.repository;

import com.yorijori.catalog.domain.IngredientImportPlan.Evidence;
import com.yorijori.catalog.domain.IngredientImportPlan.Review;
import com.yorijori.catalog.domain.ReviewedIngredients;
import com.yorijori.catalog.domain.SearchProduct.Allergen;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 추천용 발행판을 만들 때 쓰는 현재 상품 데이터. 발행 트랜잭션 안에서 읽어 모두 같은 시점의 값이 되게 한다. */
@Repository
@RequiredArgsConstructor
public class RecommendationSourceRepository {
    private final JdbcClient jdbc;
    private final IngredientImportRepository ingredientImports;

    public record Dictionary(String version, String contentSha256, boolean published) {}

    public record Attribute(String kind, boolean matchEligible) {}

    /** matchCandidateIds가 null이면 적재 배치가 취향용 속성을 따로 정하지 않은 상품이다. */
    public record Product(String productId, String catalogVersion, String department, List<String> categoryPath,
            String categoryId, String categoryName, BigDecimal priceKrw, Boolean soldOut, Boolean recommendable,
            List<String> matchCandidateIds, Double popularityScore, long sourceRevision) {}

    public boolean publishedDictionary(String version) {
        return jdbc.sql("SELECT count(*) FROM catalog.dictionary_release WHERE dictionary_version = :v AND status = 'PUBLISHED'")
                .param("v", version).query(Integer.class).single() == 1;
    }

    /** 삭제되지 않은 상품의 속성과 (쓰는 경우) 재료 연결이 가리키는 사전. 발행되지 않은 사전도 찾아 발행 전에 걸러 낸다. */
    public List<Dictionary> usedDictionaries(boolean withIngredients) {
        return jdbc.sql("""
                SELECT d.dictionary_version, d.content_sha256, d.status = 'PUBLISHED' FROM catalog.dictionary_release d
                 WHERE d.dictionary_version IN (
                       SELECT a.dictionary_version FROM catalog.product_attribute a
                         JOIN catalog.product p USING (product_id) WHERE p.deleted_at IS NULL
                       UNION
                       SELECT i.dictionary_version FROM catalog.product_ingredient l
                         JOIN catalog.ingredient i USING (semantic_id)
                         JOIN catalog.product p USING (product_id)
                        WHERE :withIngredients AND p.deleted_at IS NULL AND i.active)
                 ORDER BY 1
                """).param("withIngredients", withIngredients)
                .query((rs, row) -> new Dictionary(rs.getString(1), rs.getString(2), rs.getBoolean(3))).list();
    }

    // 취향용 속성은 product_attribute에 표시가 없어 적재 배치가 남긴 기록에서 읽는다.
    public List<Product> products() {
        return jdbc.sql("""
                SELECT p.product_id, p.catalog_version, p.department, p.category_id, c.name AS category_name, p.price_krw,
                       p.is_sold_out, p.recommendable, p.popularity_score, p.source_revision,
                       CASE WHEN jsonb_typeof(p.category_path) = 'array' THEN
                           ARRAY(SELECT v FROM jsonb_array_elements_text(p.category_path) WITH ORDINALITY AS e(v, n) ORDER BY n) END AS path,
                       CASE WHEN jsonb_typeof(r.payload->'preferenceMatchCandidateIds') = 'array' THEN
                           ARRAY(SELECT jsonb_array_elements_text(r.payload->'preferenceMatchCandidateIds')) END AS match_ids
                  FROM catalog.product p
                  LEFT JOIN catalog.category c ON c.category_id = p.category_id
                  LEFT JOIN catalog.catalog_release_item r
                       ON r.catalog_version = p.catalog_version AND r.product_id = p.product_id
                 WHERE p.deleted_at IS NULL
                 ORDER BY p.product_id COLLATE "C"
                """).query((rs, row) -> new Product(rs.getString("product_id"), rs.getString("catalog_version"),
                        rs.getString("department"),
                        rs.getArray("path") == null ? null : Arrays.asList((String[]) rs.getArray("path").getArray()),
                        rs.getString("category_id"), rs.getString("category_name"),
                        rs.getBigDecimal("price_krw"), rs.getObject("is_sold_out", Boolean.class),
                        rs.getObject("recommendable", Boolean.class),
                        rs.getArray("match_ids") == null ? null : List.of((String[]) rs.getArray("match_ids").getArray()),
                        rs.getObject("popularity_score", Double.class), rs.getLong("source_revision"))).list();
    }

    public Map<String, Attribute> attributeDefinitions(String dictionaryVersion) {
        Map<String, Attribute> result = new HashMap<>();
        jdbc.sql("SELECT attribute_id, kind, match_eligible FROM catalog.attribute_definition WHERE dictionary_version = :v")
                .param("v", dictionaryVersion)
                .query((RowCallbackHandler) rs -> result.put(rs.getString(1),
                        new Attribute(rs.getString(2), rs.getBoolean(3))));
        return result;
    }

    public Map<String, List<String>> attributeIds(String dictionaryVersion) {
        Map<String, List<String>> result = new HashMap<>();
        jdbc.sql("SELECT product_id, attribute_id FROM catalog.product_attribute WHERE dictionary_version = :v")
                .param("v", dictionaryVersion)
                .query((RowCallbackHandler) rs -> add(result, rs.getString(1), rs.getString(2)));
        return result;
    }

    /** 마지막 재료 적재 기록과 현재 연결을 대조한다. 철회한 기록이 마지막이면 이전 기록으로 대신하지 않는다. */
    public ReviewedIngredients reviewedIngredients(String dictionaryVersion, String catalogVersion) {
        var version = ingredientImports.currentVersion();
        if (version.isEmpty()) {
            return ReviewedIngredients.unknown("재료 적재 기록이 없음");
        }
        var release = jdbc.sql("""
                SELECT catalog_version, status, manifest->>'dictionaryVersion', manifest->>'catalogVersion', manifest->>'links',
                       coalesce(catalog_version = :prefix || (manifest->>'contentSha256')
                                AND manifest->>'appliedContentSha256' = :applied, false)
                  FROM catalog.catalog_release WHERE catalog_version = :v
                """).param("v", version.get()).param("prefix", IngredientImportRepository.PREFIX)
                .param("applied", ingredientImports.appliedContentSha256(version.get())).query((rs, row) -> new ReviewedIngredients.Release(rs.getString(1),
                        rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getBoolean(6))).single();
        String problem = ReviewedIngredients.problem(release, dictionaryVersion, catalogVersion);
        if (problem != null) {
            return ReviewedIngredients.unknown(problem);
        }
        var reviews = jdbc.sql("""
                SELECT product_id, payload->>'ingredientInfoStatus', payload->>'labelText', payload->>'reviewer',
                       payload->>'reviewedAt',
                       CASE WHEN jsonb_typeof(payload->'ingredientIds') = 'array' THEN
                           ARRAY(SELECT jsonb_array_elements_text(payload->'ingredientIds')) END
                  FROM catalog.catalog_release_item WHERE catalog_version = :v
                """).param("v", version.get()).query((rs, row) -> new Review(rs.getString(1), rs.getString(2),
                        rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getArray(6) == null ? null : Arrays.asList((String[]) rs.getArray(6).getArray()))).list();
        var links = jdbc.sql("""
                SELECT l.product_id, i.semantic_id, i.active, i.dictionary_version, l.evidence->>'type',
                       l.evidence->>'text', l.evidence->>'reviewer', l.evidence->>'reviewedAt'
                  FROM catalog.product_ingredient l JOIN catalog.ingredient i USING (semantic_id)
                 ORDER BY i.semantic_id COLLATE "C"
                """).query((rs, row) -> new ReviewedIngredients.Link(rs.getString(1), rs.getString(2), rs.getBoolean(3),
                        rs.getString(4), new Evidence(rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8))))
                .list();
        return ReviewedIngredients.of(release, reviews, links);
    }

    public Map<String, List<Allergen>> allergens() {
        Map<String, List<Allergen>> result = new HashMap<>();
        jdbc.sql("""
                SELECT product_id, allergen_code, relation_type, verification_status FROM catalog.product_allergen
                 ORDER BY allergen_code COLLATE "C", relation_type COLLATE "C"
                """).query((RowCallbackHandler) rs -> add(result, rs.getString(1),
                        new Allergen(rs.getString(2), rs.getString(3), rs.getString(4))));
        return result;
    }

    private static <T> void add(Map<String, List<T>> target, String productId, T value) {
        target.computeIfAbsent(productId, key -> new ArrayList<>()).add(value);
    }
}
