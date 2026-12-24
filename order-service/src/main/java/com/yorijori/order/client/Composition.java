package com.yorijori.order.client;

import java.util.List;

/**
 * 조합 서비스(API-CMB-I01), 커뮤니티 서비스(API-COM-I01), 우리 저장 조합(saved_combination)에서 받은
 * "조합 구성"을 장바구니에 담기 좋은 한 모양으로 맞춘 것.
 */
public record Composition(
        String title,
        String imageUrl,
        String authorNickname,      // 피드만. 저장하지 않는다 (DDL에 컬럼 없음)
        int allergyWarningCount,    // AI 조합만 의미 있음
        Integer version,            // 조합 최종 수정 버전 (AI만). cart_entry에는 자리가 없어 저장하지 않는다
        String situationKey,        // AI 조합만
        String cookMode,            // AI 조합만
        Integer headcount,          // AI 조합·피드 인원 (모르면 null)
        List<Item> items
) {
    /** skuId: 조합이 고른 SKU (없으면 null → 상품 기본 SKU). role: MAIN | SIDE. 피드는 둘 다 null. */
    public record Item(String productId, String skuId, int quantity, String role) {}
}
