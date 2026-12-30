package com.yorijori.order.repository;

import com.yorijori.order.client.ProductInfo;
import com.yorijori.order.dto.ProductChangedEvent;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * product_snapshot: 상품 서비스 응답의 캐시 (장애 대비).
 * 컬럼 대응: list_price_krw = 정가(price), price_krw = 판매가(할인가가 있으면 할인가).
 * catalog_version·source_revision은 NOT NULL이라 받기 전에는 "unversioned"·0을 넣는다.
 *
 * <p>잠금 순서: 아래 INSERT … ON CONFLICT DO UPDATE는 갱신하지 않아도 그 행을 트랜잭션 끝까지 잠근다.
 * 한 트랜잭션에서 여러 상품을 쓰는 곳(ProductLookup, ProductChangedHandler, CartService 조합 담기)은
 * 모두 상품 ID 오름차순(String 기본 정렬)으로 쓴다. 순서가 서로 다르면 두 요청이 서로의 행을 기다려 교착이 난다.
 */
@Repository
public class ProductSnapshotRepository {

    /** soldOut: true 품절, false 판매 중, null 미확인 (상품 서비스가 판매 상태를 보내지 않음). */
    /**
     * listPrice=정가(list_price_krw), salePrice=판매가(price_krw). 화면의 discountPrice 자리에는 salePrice를 쓴다
     * (CAT-I01: discountPrice=판매가). 정가가 없어도 판매가로 계산한다.
     */
    public record SnapshotRow(String productId, String name, String imageUrl, Integer listPrice, Integer salePrice,
                              Boolean soldOut) {}

    private final JdbcClient jdbc;

    public ProductSnapshotRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 판매 상태를 모르면(soldOut null) is_sold_out도 NULL로 남긴다. false(판매 중)로 바꾸지 않는다. */
    public void upsert(ProductInfo p) {
        Integer sale = p.salePrice();
        jdbc.sql("""
                        INSERT INTO product_snapshot
                               (product_id, name, brand, image_url, price_krw, list_price_krw, is_sold_out,
                                catalog_version, source_revision, deleted_at, received_at)
                        VALUES (:id, :name, :brand, :image, :sale, :list, :soldOut, :catalogVersion, :revision, NULL, now())
                        ON CONFLICT (product_id) DO UPDATE
                           SET name = EXCLUDED.name, brand = EXCLUDED.brand, image_url = EXCLUDED.image_url,
                               price_krw = EXCLUDED.price_krw, list_price_krw = EXCLUDED.list_price_krw,
                               is_sold_out = EXCLUDED.is_sold_out, catalog_version = EXCLUDED.catalog_version,
                               source_revision = GREATEST(product_snapshot.source_revision, EXCLUDED.source_revision),
                               deleted_at = NULL, received_at = now()
                         WHERE EXCLUDED.source_revision >= product_snapshot.source_revision
                            OR EXCLUDED.source_revision = 0
                        """)
                .param("id", p.productId())
                .param("name", p.name() == null ? "(이름 없음)" : p.name())
                .param("brand", p.brand())
                .param("image", p.firstImageUrl())
                .param("sale", sale)
                .param("list", p.price())
                .param("soldOut", p.soldOut())
                .param("catalogVersion", p.catalogVersionOrDefault())
                .param("revision", p.sourceRevisionOrZero())
                .update();
    }

    public Map<String, SnapshotRow> find(Collection<String> productIds) {
        Map<String, SnapshotRow> result = new HashMap<>();
        if (productIds.isEmpty()) {
            return result;
        }
        jdbc.sql("""
                        SELECT product_id, name, image_url, list_price_krw::int AS list_price, price_krw::int AS sale_price,
                               is_sold_out AS sold_out
                          FROM product_snapshot
                         WHERE product_id IN (:ids) AND deleted_at IS NULL
                        """)
                .param("ids", productIds)
                .query((rs, i) -> new SnapshotRow(rs.getString("product_id"), rs.getString("name"),
                        rs.getString("image_url"), (Integer) rs.getObject("list_price"),
                        (Integer) rs.getObject("sale_price"), (Boolean) rs.getObject("sold_out")))
                .list()
                .forEach(r -> result.put(r.productId(), r));
        return result;
    }

    /**
     * EVT-006 CREATED/UPDATED 반영. 같은 상품에서 이미 받은 source_revision 이하는 무시한다 (엄격히 >).
     * 반영됐으면 true, 구버전이라 무시됐으면 false.
     */
    public boolean applyCatalogChange(ProductChangedEvent.Product p, String catalogVersion,
                                      String allergenLabelsJson, String sourcePayloadJson) {
        BigDecimal sale = p.discountPrice(); // 판매가. 미확인(null)을 정가로 채우지 않는다 (CAT-I01)
        return jdbc.sql("""
                        INSERT INTO product_snapshot
                               (product_id, name, brand, department, category_leaf, image_url, product_url, unit,
                                price_krw, list_price_krw, is_sold_out, recommendable, mode_scope, semantic_id,
                                allergen_labels, source_review_count, source_average_rating,
                                catalog_version, source_revision, source_payload, deleted_at, received_at)
                        VALUES (:id, :name, :brand, :department, :categoryLeaf, :imageUrl, :productUrl, :unit,
                                :sale, :list, :soldOut, :recommendable, :modeScope, :semanticId,
                                CAST(:allergenLabels AS jsonb), :reviewCount, :averageRating,
                                :catalogVersion, :revision, CAST(:sourcePayload AS jsonb), NULL, CURRENT_TIMESTAMP)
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
                         WHERE EXCLUDED.source_revision > product_snapshot.source_revision
                        """)
                .param("id", p.productId())
                .param("name", p.name())
                .param("brand", p.brand())
                .param("department", p.department())
                .param("categoryLeaf", p.categoryLeaf())
                .param("imageUrl", p.imageUrl())
                .param("productUrl", p.productUrl())
                .param("unit", p.unit())
                .param("sale", sale)
                .param("list", p.price())
                .param("soldOut", p.soldOut())
                .param("recommendable", p.recommendable())
                .param("modeScope", p.modeScope())
                .param("semanticId", p.semanticId())
                .param("allergenLabels", allergenLabelsJson)
                .param("reviewCount", p.reviewCount())
                .param("averageRating", p.averageRating())
                .param("catalogVersion", catalogVersion)
                .param("revision", p.sourceRevision())
                .param("sourcePayload", sourcePayloadJson)
                .update() == 1;
    }

    /**
     * EVT-006 DELETED 반영. deleted_at을 기록하고 품절 처리한다.
     * 아직 스냅샷에 없는 상품도 삭제 흔적(tombstone)을 남겨 늦게 도착한 구버전 이벤트로 되살아나지 않게 한다.
     */
    public boolean markDeleted(ProductChangedEvent.Product p, String catalogVersion, OffsetDateTime deletedAt,
                               String sourcePayloadJson) {
        String name = (p.name() == null || p.name().isBlank()) ? "(삭제된 상품)" : p.name();
        return jdbc.sql("""
                        INSERT INTO product_snapshot
                               (product_id, name, is_sold_out, catalog_version, source_revision,
                                source_payload, deleted_at, received_at)
                        VALUES (:id, :name, TRUE, :catalogVersion, :revision,
                                CAST(:sourcePayload AS jsonb), :deletedAt, CURRENT_TIMESTAMP)
                        ON CONFLICT (product_id) DO UPDATE
                           SET is_sold_out = TRUE,
                               catalog_version = EXCLUDED.catalog_version,
                               source_revision = EXCLUDED.source_revision,
                               source_payload = EXCLUDED.source_payload,
                               deleted_at = EXCLUDED.deleted_at,
                               received_at = CURRENT_TIMESTAMP
                         WHERE EXCLUDED.source_revision > product_snapshot.source_revision
                        """)
                .param("id", p.productId())
                .param("name", name)
                .param("catalogVersion", catalogVersion)
                .param("revision", p.sourceRevision())
                .param("sourcePayload", sourcePayloadJson)
                .param("deletedAt", deletedAt)
                .update() == 1;
    }
}
