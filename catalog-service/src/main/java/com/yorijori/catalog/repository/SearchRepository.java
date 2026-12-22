package com.yorijori.catalog.repository;

import com.yorijori.catalog.domain.SearchProduct;
import com.yorijori.catalog.domain.SearchProduct.Allergen;
import com.yorijori.catalog.dto.CandidateResponse;
import com.yorijori.catalog.exception.SearchErrorCode;
import com.yorijori.common.exception.BusinessException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class SearchRepository {
    private final JdbcClient jdbc;

    public record Account(String userId, String lifecycleKey, long revision, Instant withdrawnAt) {}
    public record Execution(UUID queryId, String fingerprint, Instant issuedAt, Instant expiresAt) {}
    public record Receipt(String commandType, String requestHash) {}

    public Account lockAccount(String userId) {
        Account account = jdbc.sql("""
                SELECT user_id, lifecycle_key, revision, withdrawn_at FROM catalog.recent_search_state
                 WHERE user_id = :user FOR UPDATE
                """).param("user", userId).query((rs, row) -> new Account(rs.getString(1), rs.getString(2), rs.getLong(3),
                        rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toInstant()))
                .optional().orElseThrow(() -> new BusinessException(SearchErrorCode.SEARCH_HISTORY_NOT_READY));
        if (account.withdrawnAt() != null) { throw new BusinessException(SearchErrorCode.ACCOUNT_BLOCKED); }
        if (account.lifecycleKey().isBlank()) { throw new BusinessException(SearchErrorCode.SEARCH_HISTORY_NOT_READY); }
        return account;
    }

    public Execution findExecution(Account account, String source, UUID request) {
        return jdbc.sql("""
                SELECT query_id, request_fingerprint, issued_at, expires_at FROM catalog.search_query_execution
                 WHERE user_id = :user AND lifecycle_key = :life AND source = :source AND client_request_id = :request
                """).param("user", account.userId()).param("life", account.lifecycleKey())
                .param("source", source).param("request", request)
                .query((rs, row) -> new Execution(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant())).optional().orElse(null);
    }

    public Execution executionById(Account account, String source, UUID id) {
        return jdbc.sql("""
                SELECT query_id, request_fingerprint, issued_at, expires_at FROM catalog.search_query_execution
                 WHERE query_id = :id AND user_id = :user AND lifecycle_key = :life AND source = :source
                """).param("id", id).param("user", account.userId()).param("life", account.lifecycleKey())
                .param("source", source).query((rs, row) -> new Execution(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant()))
                .optional().orElseThrow(() -> new BusinessException(SearchErrorCode.SEARCH_QUERY_EXPIRED));
    }

    public void createExecution(Account account, String source, UUID request, Execution execution) {
        jdbc.sql("""
                INSERT INTO catalog.search_query_execution
                  (query_id, user_id, lifecycle_key, source, client_request_id, request_fingerprint, issued_at, expires_at)
                VALUES (:id, :user, :life, :source, :request, :hash, :issued, :expires)
                """).param("id", execution.queryId()).param("user", account.userId()).param("life", account.lifecycleKey())
                .param("source", source).param("request", request).param("hash", execution.fingerprint())
                .param("issued", Timestamp.from(execution.issuedAt())).param("expires", Timestamp.from(execution.expiresAt()))
                .update();
    }

    public Receipt receipt(Account account, UUID id) {
        return jdbc.sql("""
                SELECT command_type, request_hash FROM catalog.command_receipt
                 WHERE user_id = :user AND lifecycle_key = :life AND command_id = :id
                """).param("user", account.userId()).param("life", account.lifecycleKey()).param("id", id)
                .query((rs, row) -> new Receipt(rs.getString(1), rs.getString(2))).optional().orElse(null);
    }

    public void recordHistory(Account account, UUID request, String fingerprint, String normalized, String display, Instant now) {
        jdbc.sql("""
                INSERT INTO catalog.recent_search (user_id, normalized_query, query_text, searched_at, deleted_at)
                VALUES (:user, :normalized, :display, :now, NULL)
                ON CONFLICT (user_id, normalized_query) DO UPDATE
                    SET query_text = EXCLUDED.query_text, searched_at = EXCLUDED.searched_at, deleted_at = NULL
                """).param("user", account.userId()).param("normalized", normalized).param("display", display)
                .param("now", Timestamp.from(now)).update();
        jdbc.sql("""
                DELETE FROM catalog.recent_search WHERE user_id = :user AND deleted_at IS NULL AND normalized_query IN
                    (SELECT normalized_query FROM catalog.recent_search WHERE user_id = :user AND deleted_at IS NULL
                     ORDER BY searched_at DESC, normalized_query COLLATE "C" LIMIT ALL OFFSET 10)
                """).param("user", account.userId()).update();
        jdbc.sql("UPDATE catalog.recent_search_state SET revision = revision + 1 WHERE user_id = :user")
                .param("user", account.userId()).update();
        jdbc.sql("""
                INSERT INTO catalog.command_receipt (user_id, lifecycle_key, command_id, command_type, request_hash, result_code)
                VALUES (:user, :life, :id, 'RECENT_RECORD', :hash, 'OK')
                """).param("user", account.userId()).param("life", account.lifecycleKey()).param("id", request)
                .param("hash", fingerprint).update();
    }

    public boolean publishedDictionary(String version) {
        return version != null && jdbc.sql("""
                SELECT count(*) FROM catalog.dictionary_release WHERE dictionary_version = :version AND status = 'PUBLISHED'
                """).param("version", version).query(Integer.class).single() == 1;
    }

    // NFKC 일치와 원형 ID 정렬을 동일하게 적용한다. 현재 14,431건 기준이며 성능 개선은 실측 후 결정한다.
    public List<SearchProduct> products() {
        var allergens = new HashMap<String, List<Allergen>>();
        jdbc.sql("""
                SELECT a.product_id, a.allergen_code, a.relation_type, a.verification_status
                  FROM catalog.product_allergen a JOIN catalog.product p USING (product_id)
                 WHERE p.deleted_at IS NULL ORDER BY a.product_id COLLATE "C", a.allergen_code, a.relation_type
                """).query((rs, row) -> {
                    allergens.computeIfAbsent(rs.getString(1), ignored -> new ArrayList<>())
                            .add(new Allergen(rs.getString(2), rs.getString(3), rs.getString(4)));
                    return 0;
                }).list();
        return jdbc.sql("""
                SELECT product_id, name, brand, image_url, list_price_krw, price_krw, is_sold_out,
                       source_average_rating, source_review_count, popularity_score, category_id, category_path::text,
                       mode_scope, semantic_id, catalog_version, source_revision
                  FROM catalog.product WHERE deleted_at IS NULL
                """).query((rs, row) -> new SearchProduct(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getBigDecimal(5), rs.getBigDecimal(6), rs.getObject(7, Boolean.class), rs.getBigDecimal(8),
                        rs.getObject(9, Long.class), rs.getObject(10, Double.class), rs.getString(11), rs.getString(12),
                        rs.getString(13), rs.getString(14), rs.getString(15), rs.getLong(16),
                        List.copyOf(allergens.getOrDefault(rs.getString(1), List.of())))).list();
    }

    public List<String> ingredientProducts(String normalized, String version) {
        // 이름·별칭은 Java에서 NFKC 비교한다. 입력을 SQL 조각으로 사용하지 않는다.
        var ids = new java.util.HashSet<String>();
        jdbc.sql("""
                SELECT i.semantic_id, i.canonical_name, a.alias_name FROM catalog.ingredient i
                LEFT JOIN catalog.ingredient_alias a USING (semantic_id)
                WHERE i.active = true AND i.dictionary_version = :version
                """).param("version", version).query((rs, row) -> {
                    if (com.yorijori.catalog.domain.SearchText.normalize(rs.getString(2)).equals(normalized)
                            || (rs.getString(3) != null && com.yorijori.catalog.domain.SearchText.normalize(rs.getString(3)).equals(normalized))) {
                        ids.add(rs.getString(1));
                    }
                    return 0;
                }).list();
        if (ids.isEmpty()) { return List.of(); }
        return jdbc.sql("SELECT DISTINCT product_id FROM catalog.product_ingredient WHERE semantic_id IN (:ids)")
                .param("ids", ids).query(String.class).list();
    }

    public List<CandidateResponse.Ingredient> ingredients(String product, String version) {
        return jdbc.sql("""
                SELECT i.semantic_id, i.canonical_name AS name FROM catalog.product_ingredient pi
                JOIN catalog.ingredient i USING (semantic_id)
                WHERE pi.product_id = :product AND i.active = true AND i.dictionary_version = :version
                ORDER BY i.semantic_id COLLATE "C"
                """).param("product", product).param("version", version)
                .query(CandidateResponse.Ingredient.class).list();
    }

    public List<CandidateResponse.Attribute> attributes(String product, String version) {
        return jdbc.sql("""
                SELECT d.attribute_id, d.kind, d.value FROM catalog.product_attribute a
                JOIN catalog.attribute_definition d USING (dictionary_version, attribute_id)
                WHERE a.product_id = :product AND a.dictionary_version = :version
                ORDER BY d.attribute_id COLLATE "C"
                """).param("product", product).param("version", version)
                .query(CandidateResponse.Attribute.class).list();
    }
}
