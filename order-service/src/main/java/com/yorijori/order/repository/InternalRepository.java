package com.yorijori.order.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** 내부 API 쿼리. 구매 조회는 PAID 주문만 본다 (PENDING·FAILED는 산 것이 아니다). 쓰기는 I04 공유 표시뿐. */
@Repository
public class InternalRepository {

    private final JdbcClient jdbc;

    public InternalRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ I01

    /**
     * since 이후 만든 장바구니 묶음(cart_entry.created_at)에 든 상품 줄 수. 팀 명세 DB-37의 근사값:
     * 이미 담긴 상품의 수량 증가, 담았다가 지운 상품은 안 센다. 조합은 안의 상품 줄 수만큼 센다 [가정].
     */
    public int countAddedSince(String cartId, OffsetDateTime since) {
        return jdbc.sql("""
                        SELECT count(*) FROM orders__cart_item i
                          JOIN orders__cart_entry e ON e.entry_id = i.entry_id
                         WHERE e.cart_id = :cartId AND e.created_at >= :since
                        """)
                .param("cartId", cartId).param("since", since).query(Integer.class).single();
    }

    // ------------------------------------------------------------------ I02

    public record PcRow(String purchaseCombinationId, String orderId, OffsetDateTime purchasedAt, String title,
                        String imageUrl, Integer servings, String situationCode, String orderGroupId) {}

    public record LineRow(String orderGroupId, String productId, String skuId, int quantity, String role,
                          String productName, BigDecimal unitPrice, BigDecimal lineTotal) {}

    /** 이 사용자의 결제 완료 구매 조합. ids가 있으면 그것만, shared가 있으면 공유한 것/안 한 것만. 결제 최신순. */
    public List<PcRow> findPurchased(String userId, Collection<String> ids, Boolean shared) {
        String filter = (ids.isEmpty() ? "" : " AND pc.purchase_combination_id IN (:ids)")
                + (shared == null ? "" : shared ? " AND pc.shared_post_id IS NOT NULL" : " AND pc.shared_post_id IS NULL");
        var spec = jdbc.sql("""
                        SELECT pc.purchase_combination_id, o.order_id, pc.purchased_at, pc.title, pc.image_url,
                               pc.servings, COALESCE(pc.situation_code, g.situation_key_snapshot) AS situation,
                               g.order_group_id
                          FROM orders__purchased_combination pc
                          JOIN orders__order_group g ON g.order_group_id = pc.order_group_id
                          JOIN orders__purchase_order o ON o.order_id = g.order_id
                         WHERE pc.user_id = :userId AND o.status = 'PAID'
                        """ + filter + """
                         ORDER BY pc.purchased_at DESC, pc.purchase_combination_id DESC
                        """)
                .param("userId", userId);
        if (!ids.isEmpty()) {
            spec = spec.param("ids", ids);
        }
        return spec.query((rs, i) -> new PcRow(rs.getString("purchase_combination_id"), rs.getString("order_id"),
                        rs.getObject("purchased_at", OffsetDateTime.class), rs.getString("title"),
                        rs.getString("image_url"), (Integer) rs.getObject("servings"), rs.getString("situation"),
                        rs.getString("order_group_id")))
                .list();
    }

    /** 그룹들의 결제 줄. 메인 먼저, 그다음 줄 순서. */
    public List<LineRow> findLines(Collection<String> groupIds) {
        if (groupIds.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("""
                        SELECT order_group_id, product_id, sku_id, quantity, role, product_name_snapshot,
                               unit_price_krw, paid_line_total_krw
                          FROM orders__order_line
                         WHERE order_group_id IN (:ids)
                         ORDER BY order_group_id, CASE role WHEN 'MAIN' THEN 0 ELSE 1 END, order_line_id
                        """)
                .param("ids", groupIds)
                .query((rs, i) -> new LineRow(rs.getString("order_group_id"), rs.getString("product_id"),
                        rs.getString("sku_id"), rs.getInt("quantity"), rs.getString("role"),
                        rs.getString("product_name_snapshot"), rs.getBigDecimal("unit_price_krw"),
                        rs.getBigDecimal("paid_line_total_krw")))
                .list();
    }

    // ------------------------------------------------------------------ I03

    public record LastPurchase(String productId, OffsetDateTime lastPaidAt) {}

    /** 일반 상품 결제와 조합 결제를 모두 본다 (order_line은 그룹 종류와 관계없이 같은 테이블). */
    public List<LastPurchase> findLastPurchases(String userId, Collection<String> productIds) {
        if (productIds.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("""
                        SELECT l.product_id, max(o.paid_at) AS last_paid_at
                          FROM orders__order_line l
                          JOIN orders__order_group g ON g.order_group_id = l.order_group_id
                          JOIN orders__purchase_order o ON o.order_id = g.order_id
                         WHERE o.user_id = :userId AND o.status = 'PAID' AND l.product_id IN (:ids)
                         GROUP BY l.product_id
                        """)
                .param("userId", userId).param("ids", productIds)
                .query((rs, i) -> new LastPurchase(rs.getString("product_id"),
                        rs.getObject("last_paid_at", OffsetDateTime.class)))
                .list();
    }

    // ------------------------------------------------------------------ I04

    public record ShareTarget(String userId, String orderStatus) {}

    public Optional<ShareTarget> findShareTarget(String purchaseCombinationId) {
        return jdbc.sql("""
                        SELECT pc.user_id, o.status
                          FROM orders__purchased_combination pc
                          JOIN orders__order_group g ON g.order_group_id = pc.order_group_id
                          JOIN orders__purchase_order o ON o.order_id = g.order_id
                         WHERE pc.purchase_combination_id = :id
                        """)
                .param("id", purchaseCombinationId)
                .query((rs, i) -> new ShareTarget(rs.getString("user_id"), rs.getString("status")))
                .optional();
    }

    /**
     * 공유 표시. 아직 공유 전이거나, 다른 피드가 더 나중 시각으로 왔을 때만 바뀐다.
     * 조건을 UPDATE 한 문장에 넣어, 재전송·순서가 뒤바뀐 요청이 동시에 와도 가장 나중 것이 남는다.
     */
    public void markShared(String purchaseCombinationId, String feedId, OffsetDateTime sharedAt) {
        jdbc.sql("""
                        UPDATE orders__purchased_combination
                           SET shared_post_id = :feedId, shared_at = :sharedAt
                         WHERE purchase_combination_id = :id
                           AND (shared_post_id IS NULL OR (shared_post_id <> :feedId AND shared_at < :sharedAt))
                        """)
                .param("id", purchaseCombinationId).param("feedId", feedId).param("sharedAt", sharedAt).update();
    }

    public Optional<String> findSharedPostId(String purchaseCombinationId) {
        return jdbc.sql("SELECT shared_post_id FROM orders__purchased_combination WHERE purchase_combination_id = :id")
                .param("id", purchaseCombinationId).query(String.class).optional();
    }

    // ------------------------------------------------------------------ I05

    public record SavedState(String savedCombinationId, boolean saved, long sourceVersion) {}

    /**
     * 이 AI 조합으로 만든 사용자의 저장 조합. 7일 지난 임시 저장은 없는 것으로 본다(ORD-023과 같은 기준).
     * 유일 제약이 없어(DB-30) 여러 행이면 가장 최근 수정한 것 [가정].
     */
    public Optional<SavedState> findByCombination(String userId, String combinationId, OffsetDateTime draftSince) {
        return jdbc.sql("""
                        SELECT saved_combination_id, is_saved, source_version
                          FROM orders__saved_combination
                         WHERE user_id = :userId AND source_combination_id = :combinationId
                           AND (is_saved OR saved_at >= :draftSince)
                         ORDER BY updated_at DESC, saved_combination_id DESC
                         LIMIT 1
                        """)
                .param("userId", userId).param("combinationId", combinationId).param("draftSince", draftSince)
                .query((rs, i) -> new SavedState(rs.getString("saved_combination_id"), rs.getBoolean("is_saved"),
                        rs.getLong("source_version")))
                .optional();
    }
}
