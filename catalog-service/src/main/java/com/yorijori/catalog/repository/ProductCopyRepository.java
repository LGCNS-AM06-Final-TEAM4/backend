package com.yorijori.catalog.repository;

import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class ProductCopyRepository {
    private final JdbcClient jdbc;

    public record Row(String productId, Instant deletedAt) {}

    /** 삭제된 상품도 포함해 상품 ID 순으로 읽는다. since가 null이면 전체, after가 빈 문자열이면 처음부터다. */
    public List<Row> findAfter(String after, Instant since, int limit) {
        return jdbc.sql("""
                SELECT product_id, deleted_at FROM catalog.product
                 WHERE product_id COLLATE "C" > :after
                   AND (CAST(:since AS timestamptz) IS NULL OR updated_at >= :since)
                 ORDER BY product_id COLLATE "C" LIMIT :limit
                """).param("after", after)
                .param("since", since == null ? null : since.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("limit", limit)
                .query((rs, row) -> new Row(rs.getString(1),
                        rs.getTimestamp(2) == null ? null : rs.getTimestamp(2).toInstant())).list();
    }
}
