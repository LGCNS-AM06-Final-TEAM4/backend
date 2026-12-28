package com.yorijori.catalog.repository;

import com.yorijori.catalog.domain.ProductImages;
import com.yorijori.catalog.domain.ProductPrice;
import com.yorijori.catalog.domain.SaleStatus;
import com.yorijori.catalog.dto.ProductBatchResponse;
import com.yorijori.catalog.dto.ProductBatchResponse.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class ProductBatchRepository {
    private final JdbcClient jdbc;

    // 목록별로 일괄 조회해 이미지 × 재료 × 속성의 행 증폭을 피한다.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProductBatchResponse find(List<String> ids) {
        var found = items(ids, false);
        return new ProductBatchResponse(ids.stream().filter(found::containsKey).map(found::get).toList(),
                ids.stream().filter(id -> !found.containsKey(id)).toList());
    }

    /** 상품 사본 순회(API-CAT-I03)용. 삭제된 상품도 같은 형식으로 준다. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Item> findIncludingDeleted(List<String> ids) {
        return items(ids, true);
    }

    private Map<String, Item> items(List<String> ids, boolean includeDeleted) {
        var images = grouped(ids, """
                SELECT product_id, image_url FROM catalog.product_image
                WHERE product_id IN (:ids) AND image_kind = 'GALLERY' AND sort_order >= 0
                ORDER BY sort_order, image_id COLLATE "C"
                """, (rs, n) -> rs.getString(2));
        var allergens = grouped(ids, """
                SELECT product_id, allergen_code, relation_type, verification_status FROM catalog.product_allergen
                WHERE product_id IN (:ids) AND relation_type IN ('CONTAINS','MAY_CONTAIN')
                ORDER BY allergen_code, relation_type
                """, (rs, n) -> new Allergen(rs.getString(2), rs.getString(3), rs.getString(4)));
        var ingredients = grouped(ids, """
                SELECT product_id, semantic_id, canonical_name, dictionary_version
                FROM catalog.product_ingredient JOIN catalog.ingredient USING (semantic_id)
                JOIN catalog.dictionary_release USING (dictionary_version)
                WHERE product_id IN (:ids) AND active AND status = 'PUBLISHED' ORDER BY semantic_id
                """, (rs, n) -> new Versioned<>(rs.getString(4), new Ingredient(rs.getString(2), rs.getString(3))));
        var attributes = grouped(ids, """
                SELECT product_id, attribute_id, kind, value, dictionary_version
                FROM catalog.product_attribute JOIN catalog.attribute_definition USING (dictionary_version, attribute_id)
                JOIN catalog.dictionary_release USING (dictionary_version)
                WHERE product_id IN (:ids) AND status = 'PUBLISHED' ORDER BY attribute_id
                """, (rs, n) -> new Versioned<>(rs.getString(5),
                        new Attribute(rs.getString(2), rs.getString(3), rs.getString(4))));
        Map<String, Item> found = new HashMap<>();
        jdbc.sql("""
                SELECT p.*, d.dictionary_version, CASE WHEN d.dictionary_version IS NOT NULL
                    THEN i.semantic_id END AS published_semantic_id,
                       ARRAY(SELECT elem #>> '{}' FROM jsonb_array_elements(
                           CASE WHEN jsonb_typeof(category_path) = 'array' THEN category_path ELSE '[]' END
                       ) elem WHERE jsonb_typeof(elem) = 'string') AS path
                FROM catalog.product p
                LEFT JOIN catalog.ingredient i ON i.semantic_id = p.semantic_id AND i.active
                LEFT JOIN catalog.dictionary_release d ON d.dictionary_version = i.dictionary_version
                    AND d.status = 'PUBLISHED'
                WHERE p.product_id IN (:ids) AND (:includeDeleted OR p.deleted_at IS NULL)
                """).param("ids", ids).param("includeDeleted", includeDeleted).query((rs, n) -> {
            String id = rs.getString("product_id");
            var gallery = ProductImages.of(rs.getString("image_url"), images.getOrDefault(id, List.of()));
            var price = ProductPrice.from(rs.getBigDecimal("list_price_krw"), rs.getBigDecimal("price_krw"));
            Boolean soldOut = rs.getObject("is_sold_out", Boolean.class);
            var parts = ingredients.getOrDefault(id, List.of());
            var tags = attributes.getOrDefault(id, List.of());
            var versions = new LinkedHashSet<String>();
            if (rs.getString("dictionary_version") != null) {
                versions.add(rs.getString("dictionary_version"));
            }
            parts.forEach(part -> versions.add(part.version()));
            tags.forEach(tag -> versions.add(tag.version()));
            // 대표 재료의 사전 판이 있으면 그 판을 사용한다. 혼재된 판을 임의로 합치지 않는다.
            String version = versions.size() == 1 ? versions.iterator().next() : rs.getString("dictionary_version");
            long revision = rs.getLong("source_revision");
            if (revision < 0) {
                throw new IllegalStateException("Invalid catalog source revision");
            }
            return new Item(id, rs.getString("name"), rs.getString("brand"), gallery.urls(), gallery.version(),
                    price.listPrice(), price.salePrice(), price.discountRate(), rs.getBigDecimal("source_average_rating"),
                    rs.getObject("source_review_count", Long.class), rs.getObject("popularity_score", Double.class),
                    SaleStatus.from(soldOut), soldOut, rs.getString("category_id"),
                    List.of((String[]) rs.getArray("path").getArray()), rs.getString("mode_scope"),
                    rs.getString("published_semantic_id"), allergens.getOrDefault(id, List.of()),
                    matching(parts, version), matching(tags, version), version, rs.getString("catalog_version"),
                    Long.toString(revision));
        }).list().forEach(item -> found.put(item.productId(), item));
        return found;
    }

    private record Versioned<T>(String version, T value) {}

    private static <T> List<T> matching(List<Versioned<T>> rows, String version) {
        return rows.stream().filter(row -> row.version().equals(version)).map(Versioned::value).toList();
    }

    private <T> Map<String, List<T>> grouped(List<String> ids, String sql, RowMapper<T> mapper) {
        Map<String, List<T>> result = new HashMap<>();
        jdbc.sql(sql).param("ids", ids).query((org.springframework.jdbc.core.RowCallbackHandler) rs -> {
            T value = mapper.mapRow(rs, rs.getRow());
            result.computeIfAbsent(rs.getString(1), key -> new ArrayList<>()).add(value);
        });
        return result;
    }
}
