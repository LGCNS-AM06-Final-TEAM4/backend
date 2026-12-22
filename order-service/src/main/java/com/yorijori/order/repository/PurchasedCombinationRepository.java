package com.yorijori.order.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 결제한 조합 읽기 (ORD-025·021). purchased_combination + 그 주문 그룹(order_group) + 결제 줄(order_line).
 * 구매 조합은 결제(ORD-011·012) 때만 만들어지고 여기서는 바꾸지 않는다 (공유 표시는 ORD-I04).
 */
@Repository
public class PurchasedCombinationRepository {

    /** 구매 조합 + 주문 그룹 정보. groupKind·groupSource로 이어진 저장 조합을 찾는다. */
    public record PurchasedRow(String purchaseCombinationId, String userId, String title, String imageUrl,
                               Integer servings, String situationCode, OffsetDateTime purchasedAt,
                               String orderGroupId, String groupKind, String groupSource, String sharedPostId) {}

    public record LineRow(String productId, String skuId, String name, String imageUrl, String role, int quantity,
                          BigDecimal unitPrice) {}

    private final JdbcClient jdbc;

    public PurchasedCombinationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<PurchasedRow> find(String purchaseCombinationId) {
        return jdbc.sql("""
                        SELECT pc.purchase_combination_id, pc.user_id, pc.title, pc.image_url, pc.servings,
                               COALESCE(pc.situation_code, g.situation_key_snapshot) AS situation, pc.purchased_at,
                               g.order_group_id, g.group_kind, g.source_combination_id, pc.shared_post_id
                          FROM purchased_combination pc
                          JOIN order_group g ON g.order_group_id = pc.order_group_id
                         WHERE pc.purchase_combination_id = :id
                        """)
                .param("id", purchaseCombinationId)
                .query((rs, i) -> new PurchasedRow(rs.getString("purchase_combination_id"), rs.getString("user_id"),
                        rs.getString("title"), rs.getString("image_url"), (Integer) rs.getObject("servings"),
                        rs.getString("situation"), rs.getObject("purchased_at", OffsetDateTime.class),
                        rs.getString("order_group_id"), rs.getString("group_kind"),
                        rs.getString("source_combination_id"), rs.getString("shared_post_id")))
                .optional();
    }

    /** 주어진 ID 중 이 사용자의 구매 조합 ID인 것. ID가 UUID라 접두어로 구분할 수 없어 테이블로 확인한다. */
    public Set<String> findExistingIds(String userId, Collection<String> ids) {
        if (ids.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(jdbc.sql("""
                        SELECT purchase_combination_id FROM purchased_combination
                         WHERE user_id = :userId AND purchase_combination_id IN (:ids)
                        """)
                .param("userId", userId)
                .param("ids", ids)
                .query(String.class)
                .list());
    }

    /** 결제한 구성 (품절로 빠진 상품은 처음부터 없다). 메인 먼저, 그다음 결제 줄 순서. */
    public List<LineRow> findLines(String orderGroupId) {
        return jdbc.sql("""
                        SELECT product_id, sku_id, product_name_snapshot, image_url_snapshot, role, quantity, unit_price_krw
                          FROM order_line
                         WHERE order_group_id = :id
                         ORDER BY CASE role WHEN 'MAIN' THEN 0 ELSE 1 END, order_line_id
                        """)
                .param("id", orderGroupId)
                .query((rs, i) -> new LineRow(rs.getString("product_id"), rs.getString("sku_id"),
                        rs.getString("product_name_snapshot"), rs.getString("image_url_snapshot"), rs.getString("role"),
                        rs.getInt("quantity"), rs.getBigDecimal("unit_price_krw")))
                .list();
    }
}
