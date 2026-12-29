package com.yorijori.catalog.dto;

import java.util.List;

/**
 * 검수한 재료사전 파일. 재료·별칭·상품 연결의 전체 상태를 담으며 일부만 담은 증분 파일이 아니다.
 *
 * @param catalogVersion 검수할 때 본 상품 데이터 버전
 */
public record IngredientImportFile(String schemaVersion, String dictionaryVersion, String catalogVersion,
        List<Ingredient> ingredients, List<Product> products) {
    public static final String SCHEMA_VERSION = "ingredient-import-1";

    /** approvalStatus는 APPROVED 또는 UNAPPROVED다. */
    public record Ingredient(String semanticId, String canonicalName, String approvalStatus, List<String> aliases) {}

    /**
     * reviewStatus는 VERIFIED 또는 UNVERIFIED다. VERIFIED이고 ingredients가 빈 배열이면 사전에 있는 재료가 없음을 확인한 상품이다.
     *
     * @param labelText 검수자가 본 원재료 표시 원문
     * @param reviewedAt ISO-8601 UTC 시각
     */
    public record Product(String productId, String reviewStatus, String labelText, String reviewer, String reviewedAt,
            List<Link> ingredients) {}

    /** evidenceText는 labelText 안에서 이 재료를 가리키는 부분이다. */
    public record Link(String semanticId, String evidenceText) {}
}
