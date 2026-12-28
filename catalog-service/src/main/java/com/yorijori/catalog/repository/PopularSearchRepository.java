package com.yorijori.catalog.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class PopularSearchRepository {
    private final JdbcClient jdbc;

    public record Candidate(String productId, String name, String imageUrl) {}

    /** 이 검색에서 처음 선택한 상품이면 저장하고 true를 돌려준다. */
    public boolean insertSelection(UUID queryId, String productId, Instant selectedAt) {
        return jdbc.sql("""
                INSERT INTO catalog.search_product_selection (query_id, product_id, selected_at)
                VALUES (:query, :product, :at) ON CONFLICT (query_id, product_id) DO NOTHING
                """).param("query", queryId).param("product", productId).param("at", Timestamp.from(selectedAt))
                .update() == 1;
    }

    public void increaseCount(Instant bucketStart, String productId) {
        jdbc.sql("""
                INSERT INTO catalog.search_product_metric AS m (bucket_start, product_id, search_count)
                VALUES (:bucket, :product, 1)
                ON CONFLICT (bucket_start, product_id) DO UPDATE SET search_count = m.search_count + 1
                """).param("bucket", Timestamp.from(bucketStart)).param("product", productId).update();
    }

    /** 선택은 외래 키로 함께 지워지고 시간별 선택 수는 남는다. */
    public int deleteExpiredExecutions(Instant now) {
        return jdbc.sql("DELETE FROM catalog.search_query_execution WHERE expires_at <= :now")
                .param("now", Timestamp.from(now)).update();
    }

    public boolean collectingSince(Instant time) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM catalog.popular_search_collection WHERE started_at <= :time)")
                .param("time", Timestamp.from(time)).query(Boolean.class).single();
    }

    /** 품절 상품은 넣고, 삭제됐거나 판매 상태를 모르는 상품은 뺀다. */
    public List<Candidate> topSelected(Instant from, Instant to, int limit) {
        return jdbc.sql("""
                SELECT p.product_id, p.name, p.image_url
                  FROM catalog.search_product_metric m JOIN catalog.product p USING (product_id)
                 WHERE m.bucket_start >= :from AND m.bucket_start < :to
                   AND p.deleted_at IS NULL AND p.is_sold_out IS NOT NULL
                 GROUP BY p.product_id, p.name, p.image_url
                HAVING sum(m.search_count) > 0
                 ORDER BY sum(m.search_count) DESC, p.product_id COLLATE "C" LIMIT :limit
                """).param("from", Timestamp.from(from)).param("to", Timestamp.from(to)).param("limit", limit)
                .query((rs, row) -> new Candidate(rs.getString(1), rs.getString(2), rs.getString(3))).list();
    }

    public Optional<String> publication(Instant windowEnd) {
        return jdbc.sql("SELECT items::text FROM catalog.popular_search_publication WHERE window_end = :end")
                .param("end", Timestamp.from(windowEnd)).query(String.class).optional();
    }

    /** 이미 낸 순위는 덮어쓰지 않는다. */
    public boolean insertPublication(Instant windowEnd, String items) {
        return jdbc.sql("""
                INSERT INTO catalog.popular_search_publication (window_end, items)
                VALUES (:end, cast(:items AS jsonb)) ON CONFLICT (window_end) DO NOTHING
                """).param("end", Timestamp.from(windowEnd)).param("items", items).update() == 1;
    }
}
