package com.yorijori.order.client;

import java.util.List;

/**
 * API-CAT-I01 응답의 상품 한 개 중 order-service가 쓰는 필드.
 * skuId·optionName은 명세(API-CAT-I01)에 없어 지금은 null이다 (R-2 요청).
 * sourceRevision은 명세상 10진 정수 문자열("11")이며 Long으로 읽는다.
 */
public record ProductInfo(
        String productId,
        String skuId,
        String optionName,
        String name,
        String brand,
        List<String> imageUrls,
        Integer price,
        Integer discountPrice,
        String saleStatus,
        Boolean soldOut,
        Long sourceRevision,
        String catalogVersion
) {
    /** 카탈로그 버전이 없으면 이 값을 쓴다 (DDL catalog_version NOT NULL). */
    public static final String UNVERSIONED = "unversioned";

    public String firstImageUrl() {
        return imageUrls == null || imageUrls.isEmpty() ? null : imageUrls.get(0);
    }

    /** SKU가 없는 상품은 sku_id = product_id. */
    public String skuOrProductId() {
        return skuId == null || skuId.isBlank() ? productId : skuId;
    }

    public String catalogVersionOrDefault() {
        return catalogVersion == null || catalogVersion.isBlank() ? UNVERSIONED : catalogVersion;
    }

    public long sourceRevisionOrZero() {
        return sourceRevision == null ? 0 : sourceRevision;
    }

    /** 품절로 확인된 경우만 true. 판매 상태를 모르면(null) false이므로 담기·결제 전에 isSaleStatusUnknown()으로 먼저 막는다. */
    public boolean isSoldOut() {
        return Boolean.TRUE.equals(soldOut);
    }

    /** 상품 서비스가 판매 상태(soldOut)를 보내지 않았다. 명세: 담기·결제는 503으로 막는다. */
    public boolean isSaleStatusUnknown() {
        return soldOut == null;
    }

    /**
     * 판매가. CAT-I01 명세: price=정가(list_price_krw), discountPrice=판매가(price_krw), 미확인은 각각 null.
     * 할인이 없어도 discountPrice에 판매가가 온다. null이면 판매가 미확인이므로 정가로 대신하지 않는다.
     */
    public Integer salePrice() {
        return discountPrice;
    }

    /** 판매가를 모른다. 명세(ORD-001·011·012): 품절과 구분해 503으로 막는다. */
    public boolean isSalePriceUnknown() {
        return salePrice() == null;
    }
}
