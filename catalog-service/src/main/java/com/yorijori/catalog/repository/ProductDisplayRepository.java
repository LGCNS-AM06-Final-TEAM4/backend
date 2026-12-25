package com.yorijori.catalog.repository;

import com.yorijori.catalog.domain.ProductImages;
import com.yorijori.catalog.domain.ProductPrice;
import com.yorijori.catalog.domain.SaleStatus;
import com.yorijori.catalog.dto.ProductDisplayResponse;
import com.yorijori.catalog.dto.ProductDisplayResponse.Item;
import com.yorijori.catalog.dto.ProductDisplayResponse.Price;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class ProductDisplayRepository {
    private final JdbcClient jdbc;

    // 한 문장으로 읽어 이미지와 가격이 같은 시점의 값이 되게 한다.
    public ProductDisplayResponse find(List<String> ids) {
        Map<String, Item> found = new HashMap<>();
        jdbc.sql("""
                SELECT p.product_id, p.name, p.image_url, p.price_krw, p.is_sold_out, p.source_revision,
                       coalesce(p.source_crawled_at, p.updated_at) AS observed_at,
                       ARRAY(SELECT g.image_url FROM catalog.product_image g
                              WHERE g.product_id = p.product_id AND g.image_kind = 'GALLERY' AND g.sort_order >= 0
                              ORDER BY g.sort_order, g.image_id COLLATE "C") AS gallery
                  FROM catalog.product p
                 WHERE p.product_id IN (:ids) AND p.deleted_at IS NULL
                """).param("ids", ids).query(rs -> {
            var images = ProductImages.of(rs.getString("image_url"),
                    List.of((String[]) rs.getArray("gallery").getArray()));
            Long amount = ProductPrice.won(rs.getBigDecimal("price_krw"));
            var status = SaleStatus.from(rs.getObject("is_sold_out", Boolean.class));
            String name = rs.getString("name");
            if (name.isBlank() || images.urls().isEmpty() || amount == null || status == SaleStatus.UNKNOWN) {
                return;
            }
            String id = rs.getString("product_id");
            found.put(id, new Item(id, rs.getString("source_revision"), name, images.urls().get(0), images.version(),
                    new Price(amount, "KRW"), status, rs.getTimestamp("observed_at").toInstant()));
        });
        return new ProductDisplayResponse(ids.stream().filter(found::containsKey).map(found::get).toList(),
                ids.stream().filter(id -> !found.containsKey(id)).toList());
    }
}
