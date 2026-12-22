package com.yorijori.community.repository;

import com.yorijori.community.dto.ChangedProduct;
import java.time.OffsetDateTime;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** catalog-service 상품의 복사본. 이미 반영한 source_revision 이하의 변경은 무시한다. */
@Repository
public class ProductSnapshotRepository {

    private final JdbcClient jdbc;

    public ProductSnapshotRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 반영했으면 true, 오래된 변경이라 무시했으면 false. */
    public boolean save(ChangedProduct product, String catalogVersion, String sourcePayload) {
        return jdbc.sql("""
                        INSERT INTO product_snapshot
                               (product_id, name, brand, department, category_leaf, image_url, product_url, unit,
                                price_krw, list_price_krw, is_sold_out, recommendable, mode_scope, semantic_id,
                                allergen_labels, source_review_count, source_average_rating,
                                catalog_version, source_revision, source_payload)
                        VALUES (:productId, :name, :brand, :department, :categoryLeaf, :imageUrl, :productUrl, :unit,
                                :salePrice, :listPrice, :soldOut, :recommendable, :modeScope, :semanticId,
                                CAST(:allergenLabels AS jsonb), :reviewCount, :averageRating,
                                :catalogVersion, :sourceRevision, CAST(:sourcePayload AS jsonb))
                        ON CONFLICT (product_id) DO UPDATE
                           SET name = EXCLUDED.name,
                               brand = EXCLUDED.brand,
                               department = EXCLUDED.department,
                               category_leaf = EXCLUDED.category_leaf,
                               image_url = EXCLUDED.image_url,
                               product_url = EXCLUDED.product_url,
                               unit = EXCLUDED.unit,
                               price_krw = EXCLUDED.price_krw,
                               list_price_krw = EXCLUDED.list_price_krw,
                               is_sold_out = EXCLUDED.is_sold_out,
                               recommendable = EXCLUDED.recommendable,
                               mode_scope = EXCLUDED.mode_scope,
                               semantic_id = EXCLUDED.semantic_id,
                               allergen_labels = EXCLUDED.allergen_labels,
                               source_review_count = EXCLUDED.source_review_count,
                               source_average_rating = EXCLUDED.source_average_rating,
                               catalog_version = EXCLUDED.catalog_version,
                               source_revision = EXCLUDED.source_revision,
                               source_payload = EXCLUDED.source_payload,
                               deleted_at = NULL,
                               received_at = CURRENT_TIMESTAMP
                         WHERE product_snapshot.source_revision < EXCLUDED.source_revision
                        """)
                .param("productId", product.productId())
                .param("name", product.name())
                .param("brand", product.brand())
                .param("department", product.department())
                .param("categoryLeaf", product.categoryLeaf())
                .param("imageUrl", product.imageUrl())
                .param("productUrl", product.productUrl())
                .param("unit", product.unit())
                // 할인이 없어 판매가가 비어 오면 정가가 판매가다
                .param("salePrice", product.discountPrice() == null ? product.price() : product.discountPrice())
                .param("listPrice", product.price())
                .param("soldOut", product.soldOut())
                .param("recommendable", product.recommendable())
                .param("modeScope", product.modeScope())
                .param("semanticId", product.semanticId())
                .param("allergenLabels", product.allergenLabels() == null ? null : product.allergenLabels().toString())
                .param("reviewCount", product.reviewCount())
                .param("averageRating", product.averageRating())
                .param("catalogVersion", catalogVersion)
                .param("sourceRevision", product.sourceRevision())
                .param("sourcePayload", sourcePayload)
                .update() == 1;
    }

    /**
     * 행을 지우지 않고 삭제 시각을 남긴다. 처음 보는 상품도 기록해 두어야 늦게 도착한 이전 변경이 상품을 되살리지 않는다.
     */
    public boolean markDeleted(ChangedProduct product, String catalogVersion, OffsetDateTime deletedAt,
                               String sourcePayload) {
        return jdbc.sql("""
                        INSERT INTO product_snapshot
                               (product_id, name, is_sold_out, catalog_version, source_revision, source_payload,
                                deleted_at)
                        VALUES (:productId, COALESCE(:name, '(삭제된 상품)'), TRUE, :catalogVersion, :sourceRevision,
                                CAST(:sourcePayload AS jsonb), :deletedAt)
                        ON CONFLICT (product_id) DO UPDATE
                           SET is_sold_out = TRUE,
                               catalog_version = EXCLUDED.catalog_version,
                               source_revision = EXCLUDED.source_revision,
                               source_payload = EXCLUDED.source_payload,
                               deleted_at = EXCLUDED.deleted_at,
                               received_at = CURRENT_TIMESTAMP
                         WHERE product_snapshot.source_revision < EXCLUDED.source_revision
                        """)
                .param("productId", product.productId())
                .param("name", product.name())
                .param("catalogVersion", catalogVersion)
                .param("sourceRevision", product.sourceRevision())
                .param("sourcePayload", sourcePayload)
                .param("deletedAt", deletedAt)
                .update() == 1;
    }
}
