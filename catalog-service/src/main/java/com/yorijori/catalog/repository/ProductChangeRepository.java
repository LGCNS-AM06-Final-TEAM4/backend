package com.yorijori.catalog.repository;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/** 상품 변경 이벤트(EVT-006)를 만들 때 비교하는 지금 상품과 마지막으로 알린 상태. */
@Repository
@RequiredArgsConstructor
public class ProductChangeRepository {
    private final JdbcClient jdbc;
    private final JsonMapper json;

    /** 지금 상품에서 API-CAT-I01 항목에 없는 값. */
    public record Source(String productId, boolean deleted, String catalogVersion, long sourceRevision, String department,
            String productUrl, String unit, Boolean recommendable) {}

    /** 마지막으로 알린 상태. contentSha256이 null이면 삭제를 알린 상품이다. */
    public record State(String productId, long sourceRevision, String contentSha256, String catalogVersion) {}

    /** 여러 서버가 같은 변경을 함께 알리지 않게 한다. 트랜잭션이 끝나면 풀린다. */
    public boolean tryLock() {
        return jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtext('catalog.product-change-publish'))")
                .query(Boolean.class).single();
    }

    public List<Source> products() {
        return jdbc.sql("""
                SELECT product_id, deleted_at IS NOT NULL AS deleted, catalog_version, source_revision, department,
                       product_url, unit, recommendable
                  FROM catalog.product ORDER BY product_id COLLATE "C"
                """).query((rs, row) -> new Source(rs.getString("product_id"), rs.getBoolean("deleted"),
                        rs.getString("catalog_version"), rs.getLong("source_revision"), rs.getString("department"),
                        rs.getString("product_url"), rs.getString("unit"),
                        rs.getObject("recommendable", Boolean.class))).list();
    }

    public Map<String, State> states() {
        Map<String, State> result = new HashMap<>();
        jdbc.sql("SELECT product_id, source_revision, content_sha256, catalog_version FROM catalog.product_change_state")
                .query((RowCallbackHandler) rs -> result.put(rs.getString(1),
                        new State(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4))));
        return result;
    }

    public void saveStates(List<State> states) {
        jdbc.sql("""
                INSERT INTO catalog.product_change_state (product_id, source_revision, content_sha256, catalog_version)
                SELECT s->>'productId', (s->>'sourceRevision')::bigint, s->>'contentSha256', s->>'catalogVersion'
                  FROM jsonb_array_elements(:states::jsonb) s
                ON CONFLICT (product_id) DO UPDATE SET source_revision = EXCLUDED.source_revision,
                    content_sha256 = EXCLUDED.content_sha256, catalog_version = EXCLUDED.catalog_version
                """).param("states", json.writeValueAsString(states)).update();
    }

    /** 상품의 판을 올린다. 작아지게 바꾸지 않으며, 변경분 조회(API-CAT-I03 updatedSince)에도 나오게 한다. */
    public void raiseProductRevisions(Map<String, Long> revisions) {
        jdbc.sql("""
                UPDATE catalog.product p SET source_revision = r.value::bigint, updated_at = clock_timestamp()
                  FROM jsonb_each_text(:revisions::jsonb) r
                 WHERE p.product_id = r.key AND p.source_revision < r.value::bigint
                """).param("revisions", json.writeValueAsString(revisions)).update();
    }

    /** 이 상품 데이터 버전을 넣은 적재 배치 번호. */
    public Optional<String> batchId(String catalogVersion) {
        return jdbc.sql("""
                SELECT manifest->>'batchId' FROM catalog.catalog_release
                 WHERE catalog_version = :v AND manifest->>'batchId' IS NOT NULL
                """).param("v", catalogVersion).query(String.class).optional();
    }

    public long nextEventRevision() {
        return jdbc.sql("SELECT nextval('catalog.product_change_revision')").query(Long.class).single();
    }
}
