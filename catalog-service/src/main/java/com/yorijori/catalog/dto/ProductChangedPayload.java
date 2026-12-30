package com.yorijori.catalog.dto;

import com.yorijori.catalog.dto.ProductBatchResponse.Allergen;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * 상품 변경 이벤트(EVT-006)의 payload. 명세의 eventId는 공통 봉투에 있어 payload에 다시 넣지 않는다.
 *
 * @param loadBatchId 상품을 넣은 적재 배치 번호. 배치 기록이 없으면 null이다.
 */
public record ProductChangedPayload(String loadBatchId, String catalogVersion, List<Product> products, Instant changedAt) {

    public enum ChangeType { CREATED, UPDATED, DELETED }

    /**
     * 삭제된 상품은 productId, changeType, sourceRevision만 있고 나머지는 null이다.
     *
     * @param price 정가. 정가가 없는 상품은 null이다.
     * @param discountPrice 판매가
     */
    public record Product(String productId, ChangeType changeType, long sourceRevision, String name, String brand,
            String department, String categoryId, String categoryLeaf, String imageUrl, String productUrl, String unit,
            Long price, Long discountPrice, Boolean soldOut, Boolean recommendable, String modeScope, String semanticId,
            List<Allergen> allergenLabels, Long reviewCount, BigDecimal averageRating, List<String> attributeIds) {

        public static Product deleted(String productId, long sourceRevision) {
            return new Product(productId, ChangeType.DELETED, sourceRevision, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null);
        }

        public Product with(ChangeType type, long revision) {
            return new Product(productId, type, revision, name, brand, department, categoryId, categoryLeaf, imageUrl,
                    productUrl, unit, price, discountPrice, soldOut, recommendable, modeScope, semanticId, allergenLabels,
                    reviewCount, averageRating, attributeIds);
        }
    }
}
