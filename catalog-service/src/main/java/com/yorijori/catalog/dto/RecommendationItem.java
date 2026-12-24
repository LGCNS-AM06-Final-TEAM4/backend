package com.yorijori.catalog.dto;

import com.yorijori.catalog.domain.SaleStatus;
import com.yorijori.catalog.domain.SearchProduct.Allergen;
import java.util.List;

/**
 * 추천용 발행판의 상품 한 개. 필드는 preference 담당자 확인 전 초안이다.
 *
 * @param safetyInfoStatus 알레르기 정보가 모두 검수됐으면 COMPLETE. 재료 정보는 ingredientInfoStatus로 따로 알린다.
 * @param allergenIds 들어 있음과 들어 있을 수 있음을 합친 코드. 둘을 구분하려면 allergens를 쓴다.
 */
public record RecommendationItem(String productId, String productVersion, boolean recommendable, SaleStatus saleStatus,
        String departmentId, String categoryId, String categoryName, String homeCategoryId, String subcategoryId,
        String productTypeId, List<String> attributeIds, Price price, Double popularityScore, String safetyInfoStatus,
        String safetyMetadataVersion, String ingredientInfoStatus, List<String> ingredientIds, List<String> allergenIds, List<Allergen> allergens) {
    public record Price(Long amount, String currency) {}
}
