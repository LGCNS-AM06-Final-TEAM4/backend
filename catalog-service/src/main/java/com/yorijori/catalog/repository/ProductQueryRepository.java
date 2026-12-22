package com.yorijori.catalog.repository;

import com.yorijori.catalog.domain.Product;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class ProductQueryRepository {

    private final JdbcClient jdbc;

    // 상세 정보는 상품 수정판과 이미지 묶음 판을 독립 검증할 수 없는 조회 사본을 사용하지 않는다.
    public Optional<Product> findProduct(String productId) {
        return jdbc.sql("""
                SELECT product_id, name, brand, description_text, image_url, ingredients_text,
                       allergens_text, storage_text, list_price_krw, price_krw, is_sold_out,
                       source_average_rating, source_review_count, catalog_version, source_revision
                  FROM catalog.product
                 WHERE product_id = :id AND deleted_at IS NULL
                """)
                .param("id", productId)
                .query(Product.class)
                .optional();
    }

    public List<Product.Image> findImages(String productId) {
        return jdbc.sql("""
                SELECT image_kind, image_url
                  FROM catalog.product_image
                 WHERE product_id = :id AND image_kind IN ('GALLERY', 'DETAIL') AND sort_order >= 0
                 ORDER BY image_kind, sort_order, image_id COLLATE "C"
                """)
                .param("id", productId)
                .query(Product.Image.class)
                .list();
    }

    public List<Product.Option> findOptions(String productId) {
        return jdbc.sql("""
                SELECT sku_id, option_name, price_krw, sale_status
                  FROM catalog.product_option
                 WHERE product_id = :id
                 ORDER BY sku_id COLLATE "C"
                """)
                .param("id", productId)
                .query(Product.Option.class)
                .list();
    }
}
