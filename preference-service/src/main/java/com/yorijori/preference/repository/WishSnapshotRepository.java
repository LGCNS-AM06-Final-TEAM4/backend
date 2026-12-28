package com.yorijori.preference.repository;

import com.yorijori.preference.domain.WishProduct;
import java.math.BigDecimal;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

@Repository
@RequiredArgsConstructor
public class WishSnapshotRepository {
    private final NamedParameterJdbcTemplate db;
    private final JsonMapper json;

    public Set<String> read(List<String> batch, Map<String,WishProduct> result) {
        var missing = new LinkedHashSet<>(batch);
        db.query("""
                SELECT p.product_id,p.name,p.image_url,p.list_price_krw,p.price_krw,p.is_sold_out,
                       coalesce(p.source_payload->'recommendationV2'->>'categoryId',p.source_payload->>'categoryId'),
                       r.dictionary_version,p.deleted_at,
                       (SELECT coalesce(jsonb_agg(attribute_id ORDER BY attribute_id),'[]'::jsonb)
                          FROM preference.product_attribute_snapshot a WHERE a.product_id=p.product_id
                           AND a.dictionary_version=r.dictionary_version)
                FROM preference.product_snapshot p
                LEFT JOIN preference.catalog_replica_state r ON r.catalog_version=CASE
                    WHEN p.source_payload->'recommendationV2' IS NULL THEN p.catalog_version
                    ELSE p.source_payload->'recommendationV2'->>'catalogVersion' END
                WHERE p.product_id IN (:ids)
                """, Map.of("ids",batch), rs -> {
            String id = rs.getString(1);
            if (rs.getTimestamp(9) != null) {
                missing.remove(id);
            } else if (rs.getString(8) != null) {
                missing.remove(id);
                result.put(id,new WishProduct(id,rs.getString(2),rs.getString(3),won(rs.getBigDecimal(4)),
                        won(rs.getBigDecimal(5)),rs.getObject(6,Boolean.class),rs.getString(7),
                        List.of(json.readValue(rs.getString(10),String[].class)),rs.getString(8)));
            }
        });
        return missing;
    }

    private Long won(BigDecimal price) {
        return price == null || price.signum()<0 || price.stripTrailingZeros().scale()>0 ? null : price.longValueExact();
    }
}
