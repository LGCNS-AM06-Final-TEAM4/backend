package com.yorijori.catalog.dto;

/**
 * 재료사전 적재 건수.
 *
 * @param excludedLinks 검수하지 않은 상품에 달려 있어 넣지 않은 연결
 * @param changedRows 이번 실행에서 실제로 추가·수정·삭제한 재료·별칭·연결 행. 같은 파일을 다시 넣으면 0이다
 */
public record IngredientImportResult(String version, int ingredients, int excludedIngredients, int aliases,
        int verifiedProducts, int excludedProducts, int links, int excludedLinks, int changedRows) {}
